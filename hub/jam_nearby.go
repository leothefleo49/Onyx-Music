package main

import (
	"encoding/json"
	"net"
	"net/http"
	"sort"
	"time"
)

// Local-network Jam discovery shared with the Android app and Desktop host.
// A host answers probe datagrams on UDP 3767 with a JSON room beacon, so the
// web PWA can list / auto-join rooms on the same Wi-Fi through the Hub.
const (
	jamDiscoveryPort = 3767
	jamProbeMessage  = "ONYX_JAM_PROBE_V1"
	jamBeaconMagic   = "ONYX_JAM_ROOM_V1"
)

type JamNearbyRoom struct {
	Code   string `json:"code"`
	Host   string `json:"host"`
	Room   string `json:"room"`
	Mode   string `json:"mode"`
	Server string `json:"server"`
}

type jamBeacon struct {
	Magic  string `json:"magic"`
	Code   string `json:"code"`
	Host   string `json:"host"`
	Room   string `json:"room"`
	Mode   string `json:"mode"`
	Server string `json:"server"`
}

func (s *Server) handleJamNearby(w http.ResponseWriter, r *http.Request, _ authContext) {
	writeJSON(w, http.StatusOK, map[string]any{
		"rooms": discoverNearbyJamRooms(1200 * time.Millisecond),
	})
}

func discoverNearbyJamRooms(timeout time.Duration) []JamNearbyRoom {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return []JamNearbyRoom{}
	}
	defer conn.Close()
	_ = conn.SetWriteDeadline(time.Now().Add(300 * time.Millisecond))
	probe := []byte(jamProbeMessage)
	for _, ip := range jamBroadcastTargets() {
		_, _ = conn.WriteToUDP(probe, &net.UDPAddr{IP: ip, Port: jamDiscoveryPort})
	}
	deadline := time.Now().Add(timeout)
	rooms := make(map[string]JamNearbyRoom)
	buf := make([]byte, 2048)
	for {
		_ = conn.SetReadDeadline(deadline)
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			break
		}
		var beacon jamBeacon
		if json.Unmarshal(buf[:n], &beacon) != nil || beacon.Magic != jamBeaconMagic {
			continue
		}
		code := normalizeJamCode(beacon.Code)
		if len(code) < 3 || len(code) > 16 {
			continue
		}
		mode := beacon.Mode
		if mode != "host_only" && mode != "collaborative" {
			mode = "collaborative"
		}
		server := beacon.Server
		if server == "" {
			server = "wss://jam.clashgram.org/ws"
		}
		rooms[code] = JamNearbyRoom{
			Code:   code,
			Host:   beacon.Host,
			Room:   beacon.Room,
			Mode:   mode,
			Server: server,
		}
	}
	out := make([]JamNearbyRoom, 0, len(rooms))
	for _, room := range rooms {
		out = append(out, room)
	}
	sort.Slice(out, func(i, j int) bool {
		ni, nj := out[i].Room, out[j].Room
		if ni == "" {
			ni = out[i].Host
		}
		if nj == "" {
			nj = out[j].Host
		}
		if ni != nj {
			return ni < nj
		}
		return out[i].Code < out[j].Code
	})
	return out
}

func normalizeJamCode(raw string) string {
	out := make([]byte, 0, len(raw))
	for i := 0; i < len(raw); i++ {
		c := raw[i]
		if c >= 'a' && c <= 'z' {
			c -= 'a' - 'A'
		}
		if (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') {
			out = append(out, c)
		}
	}
	return string(out)
}

func jamBroadcastTargets() []net.IP {
	seen := map[string]bool{}
	targets := make([]net.IP, 0, 4)
	add := func(ip net.IP) {
		v4 := ip.To4()
		if v4 == nil || seen[v4.String()] {
			return
		}
		seen[v4.String()] = true
		targets = append(targets, v4)
	}
	add(net.IPv4bcast)
	ifaces, err := net.Interfaces()
	if err != nil {
		return targets
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 || iface.Flags&net.FlagBroadcast == 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			ip := ipNet.IP.To4()
			if ip == nil || ip.IsLoopback() {
				continue
			}
			mask := ipNet.Mask
			if len(mask) == net.IPv6len {
				mask = mask[12:]
			}
			if len(mask) != net.IPv4len {
				continue
			}
			b := make(net.IP, net.IPv4len)
			for i := 0; i < net.IPv4len; i++ {
				b[i] = ip[i] | ^mask[i]
			}
			add(b)
		}
	}
	return targets
}

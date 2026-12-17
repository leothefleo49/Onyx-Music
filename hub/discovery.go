package main

import (
	"context"
	"encoding/json"
	"log"
	"net"
	"strings"
	"time"
)

const discoveryPort = 3768

// StartDiscovery answers the phone's LAN broadcast. It never leaves the local
// network and only hands out a short-lived pairing code for an account that is
// allowed to Quick Pair.
func (s *Server) StartDiscovery(ctx context.Context) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: discoveryPort})
	if err != nil {
		log.Printf("discovery: %v", err)
		return
	}
	defer conn.Close()
	log.Printf("discovery listening on udp/%d", discoveryPort)

	go func() {
		<-ctx.Done()
		_ = conn.Close()
	}()

	buf := make([]byte, 256)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-ctx.Done():
				return
			default:
				continue
			}
		}
		message := strings.TrimSpace(string(buf[:n]))
		if message != "ONYX_DISCOVER_V1" {
			continue
		}
		if !isPrivateIP(remote.IP) {
			continue
		}
		response := map[string]any{
			"name":    appName,
			"version": appVersion,
			"urls":    s.URLs(":3769", false),
			"pair":    false,
		}
		if accountID := s.NearbyAccount(); accountID != "" {
			if code, expires, err := s.CreatePairCode(accountID, 2*time.Minute); err == nil {
				response["pair"] = true
				response["code"] = code
				response["expiresAt"] = expires
				if account, err := s.AccountByID(accountID); err == nil {
					response["accountName"] = account.DisplayName
					response["username"] = account.Username
				}
			}
		}
		payload, err := json.Marshal(response)
		if err != nil {
			continue
		}
		_, _ = conn.WriteToUDP(payload, remote)
	}
}

func isPrivateIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if ip.IsLoopback() {
		return true
	}
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	switch {
	case v4[0] == 10:
		return true
	case v4[0] == 192 && v4[1] == 168:
		return true
	case v4[0] == 172 && v4[1] >= 16 && v4[1] <= 31:
		return true
	case v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127:
		return true // Tailscale/CGNAT address
	default:
		return false
	}
}

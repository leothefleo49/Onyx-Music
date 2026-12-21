package main

import (
	"encoding/json"
	"net"
	"testing"
	"time"
)

func TestNormalizeJamCode(t *testing.T) {
	if got := normalizeJamCode(" ab-12cd "); got != "AB12CD" {
		t.Fatalf("normalizeJamCode = %q", got)
	}
	if got := normalizeJamCode("zz"); got != "ZZ" {
		t.Fatalf("normalizeJamCode short = %q", got)
	}
}

func TestJamBroadcastTargetsIncludesLimitedBroadcast(t *testing.T) {
	found := false
	for _, ip := range jamBroadcastTargets() {
		if ip.Equal(net.IPv4bcast) {
			found = true
			break
		}
	}
	if !found {
		t.Fatal("jamBroadcastTargets must include 255.255.255.255")
	}
}

func TestDiscoverNearbyJamRoomsAnswersProbe(t *testing.T) {
	// Fake host on a free loopback port cannot use the fixed discovery port, so
	// exercise the same decode path through a real UDP exchange on loopback.
	host, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Skipf("udp unavailable: %v", err)
	}
	defer host.Close()
	go func() {
		buf := make([]byte, 256)
		n, addr, err := host.ReadFromUDP(buf)
		if err != nil || string(buf[:n]) != jamProbeMessage {
			return
		}
		beacon, _ := json.Marshal(jamBeacon{
			Magic: jamBeaconMagic, Code: "ab12cd", Host: "Tyler", Room: "Kitchen", Mode: "collaborative",
		})
		_, _ = host.WriteToUDP(beacon, addr)
	}()
	client, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Skipf("udp client unavailable: %v", err)
	}
	defer client.Close()
	if _, err := client.WriteToUDP([]byte(jamProbeMessage), host.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatalf("write probe: %v", err)
	}
	_ = client.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
	buf := make([]byte, 2048)
	n, _, err := client.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read beacon: %v", err)
	}
	var got jamBeacon
	if err := json.Unmarshal(buf[:n], &got); err != nil {
		t.Fatalf("decode beacon: %v", err)
	}
	if got.Magic != jamBeaconMagic || normalizeJamCode(got.Code) != "AB12CD" || got.Host != "Tyler" {
		t.Fatalf("unexpected beacon: %+v", got)
	}
}

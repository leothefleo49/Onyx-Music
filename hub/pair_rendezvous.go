package main

import (
	"bytes"
	"log"
	"net/http"
	"strings"
	"time"
)

// publishPairCode makes an 8-digit code usable away from home. Quick Pair is
// UDP/LAN-only, so the phone cannot discover a Hub on another network. The Hub
// publishes only its reachable URLs under the temporary code; the phone looks
// the code up and then pairs with the URL that answers.
func (s *Server) publishPairCode(code string) {
	if code == "" {
		return
	}
	// Plain text, one URL per line. ntfy strips JSON quoting from message
	// bodies, so a JSON object would not survive round-tripping.
	body := []byte(strings.Join(s.URLs(":3769", false), "\n"))
	req, err := http.NewRequest(
		http.MethodPost,
		"https://ntfy.sh/onyx-pair-"+code,
		bytes.NewReader(body),
	)
	if err != nil {
		return
	}
	req.Header.Set("Content-Type", "text/plain; charset=utf-8")
	req.Header.Set("Title", "Onyx Hub pairing")
	// Do NOT disable caching: poll=1 reads the cached message. With
	// Cache: no the POST succeeds but the phone can never retrieve the URL.
	req.Header.Set("Firebase", "no")

	client := &http.Client{Timeout: 6 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		log.Printf("pair rendezvous: %v", err)
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 300 {
		log.Printf("pair rendezvous publication failed with status %d", resp.StatusCode)
	}
}

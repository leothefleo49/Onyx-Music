package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"sync"
	"time"
)

type EventHub struct {
	mu   sync.Mutex
	subs map[string]map[chan int64]struct{}
}

func newEventHub() *EventHub {
	return &EventHub{subs: map[string]map[chan int64]struct{}{}}
}

func (h *EventHub) Subscribe(accountID string) (<-chan int64, func()) {
	ch := make(chan int64, 16)
	h.mu.Lock()
	if h.subs[accountID] == nil {
		h.subs[accountID] = map[chan int64]struct{}{}
	}
	h.subs[accountID][ch] = struct{}{}
	h.mu.Unlock()
	unsubscribe := func() {
		h.mu.Lock()
		if set := h.subs[accountID]; set != nil {
			delete(set, ch)
			if len(set) == 0 {
				delete(h.subs, accountID)
			}
		}
		h.mu.Unlock()
	}
	return ch, unsubscribe
}

func (h *EventHub) Publish(accountID string, cursor int64) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for ch := range h.subs[accountID] {
		select {
		case ch <- cursor:
		default:
			// A slow client will catch up from its next poll; never block a write.
		}
	}
}

func (s *Server) handleEvents(w http.ResponseWriter, r *http.Request) {
	ctx, err := s.authenticate(r)
	if err != nil {
		writeError(w, http.StatusUnauthorized, "not signed in")
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		writeError(w, http.StatusInternalServerError, "streaming not supported")
		return
	}
	events, unsubscribe := s.events.Subscribe(ctx.Account.ID)
	defer unsubscribe()

	w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
	w.Header().Set("Cache-Control", "no-cache, no-transform")
	w.Header().Set("Connection", "keep-alive")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	fmt.Fprint(w, "retry: 2500\n\n")
	flusher.Flush()

	cursor, _ := s.LatestSeq(ctx.Account.ID)
	send := func(kind string, v any) {
		b, _ := json.Marshal(v)
		fmt.Fprintf(w, "event: %s\ndata: %s\n\n", kind, b)
		flusher.Flush()
	}
	send("hello", map[string]any{"cursor": cursor})

	heartbeat := time.NewTicker(20 * time.Second)
	defer heartbeat.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case seq := <-events:
			send("change", map[string]any{"cursor": seq})
		case <-heartbeat.C:
			fmt.Fprint(w, ": keep-alive\n\n")
			flusher.Flush()
		}
	}
}

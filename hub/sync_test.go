package main

import (
	"encoding/json"
	"testing"
	"time"
)

func newTestServer(t *testing.T) *Server {
	t.Helper()
	s, err := NewServer(t.TempDir())
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s
}

func TestPushDocsOnlyCountsRealChanges(t *testing.T) {
	s := newTestServer(t)
	acct, err := s.CreateAccount("tester", "Tester", "hash")
	if err != nil {
		t.Fatalf("CreateAccount: %v", err)
	}
	dev, _, err := s.CreateDevice(acct.ID, "Phone", "android")
	if err != nil {
		t.Fatalf("CreateDevice: %v", err)
	}

	payload := json.RawMessage(`{"title":"Song","artist":"Artist","totalPlayTimeMs":100}`)
	doc := Doc{Collection: "stat", ID: "song|artist", UpdatedAt: time.Now().UnixMilli(), Payload: payload}

	results, cursor, changed, err := s.PushDocs(acct.ID, dev.ID, []Doc{doc})
	if err != nil {
		t.Fatalf("first push: %v", err)
	}
	if changed != 1 || cursor == 0 || len(results) != 1 {
		t.Fatalf("first push changed=%d cursor=%d results=%d", changed, cursor, len(results))
	}

	// Same logical payload with re-ordered keys and a newer timestamp must be
	// acknowledged as applied but must not create a change row or count as a change.
	same := Doc{
		Collection: "stat",
		ID:         "song|artist",
		UpdatedAt:  doc.UpdatedAt + 1000,
		Payload:    json.RawMessage(`{"artist":"Artist","totalPlayTimeMs":100,"title":"Song"}`),
	}
	_, _, changed, err = s.PushDocs(acct.ID, dev.ID, []Doc{same})
	if err != nil {
		t.Fatalf("second push: %v", err)
	}
	if changed != 0 {
		t.Fatalf("identical push reported changed=%d, want 0", changed)
	}
	var rows int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM changes WHERE account_id=? AND collection='stat' AND doc_id='song|artist'`, acct.ID).Scan(&rows); err != nil {
		t.Fatalf("count changes: %v", err)
	}
	if rows != 1 {
		t.Fatalf("change rows=%d, want 1 (latest snapshot only)", rows)
	}

	// A real edit must produce a new change row and prune the previous one.
	same.UpdatedAt += 5000
	same.Payload = json.RawMessage(`{"artist":"Artist","totalPlayTimeMs":5000,"title":"Song"}`)
	_, cursor2, changed, err := s.PushDocs(acct.ID, dev.ID, []Doc{same})
	if err != nil {
		t.Fatalf("third push: %v", err)
	}
	if changed != 1 || cursor2 <= cursor {
		t.Fatalf("edit changed=%d cursor=%d (prev %d)", changed, cursor2, cursor)
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM changes WHERE account_id=? AND collection='stat' AND doc_id='song|artist'`, acct.ID).Scan(&rows); err != nil {
		t.Fatalf("count changes: %v", err)
	}
	if rows != 1 {
		t.Fatalf("change rows after edit=%d, want 1", rows)
	}
}

func TestPushDocsAcknowledgesDeviceLocalSettings(t *testing.T) {
	s := newTestServer(t)
	acct, _ := s.CreateAccount("tester", "Tester", "hash")
	dev, _, _ := s.CreateDevice(acct.ID, "Phone", "android")
	doc := Doc{
		Collection: "setting",
		ID:         "lw_now_playing",
		UpdatedAt:  time.Now().UnixMilli(),
		Payload:    json.RawMessage(`{"positionMs":1234}`),
	}
	_, _, changed, err := s.PushDocs(acct.ID, dev.ID, []Doc{doc})
	if err != nil {
		t.Fatalf("push: %v", err)
	}
	if changed != 0 {
		t.Fatalf("device-local setting counted as change: %d", changed)
	}
	var rows int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM changes WHERE collection='setting' AND doc_id='lw_now_playing'`).Scan(&rows); err != nil {
		t.Fatalf("count: %v", err)
	}
	if rows != 0 {
		t.Fatalf("device-local setting stored in changes: %d", rows)
	}
}

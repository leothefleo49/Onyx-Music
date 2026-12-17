package main

import (
	"net/http"
	"strconv"
)

type pushRequest struct {
	Docs []Doc `json:"docs"`
}

func (s *Server) handlePush(w http.ResponseWriter, r *http.Request, ctx authContext) {
	var req pushRequest
	if !readJSON(w, r, &req, 24<<20) {
		return
	}
	if len(req.Docs) == 0 {
		w.Header().Set("X-Onyx-Changed", "0")
		writeJSON(w, http.StatusOK, map[string]any{"results": []any{}, "cursor": 0})
		return
	}
	if len(req.Docs) > 1000 {
		writeError(w, http.StatusBadRequest, "at most 1000 documents per push")
		return
	}
	results, cursor, changed, err := s.PushDocs(ctx.Account.ID, ctx.Device.ID, req.Docs)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	// Only a push that actually changed stored documents should wake other
	// devices. Publishing on no-op pushes created an event -> pull -> re-push
	// feedback loop that kept the phone syncing every ~20 seconds all day.
	if changed > 0 && cursor > 0 {
		s.events.Publish(ctx.Account.ID, cursor)
	}
	w.Header().Set("X-Onyx-Changed", strconv.Itoa(changed))
	writeJSON(w, http.StatusOK, map[string]any{
		"results": results,
		"cursor":  cursor,
		"changed": changed,
	})
}

func (s *Server) handleChanges(w http.ResponseWriter, r *http.Request, ctx authContext) {
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	docs, cursor, hasMore, err := s.ChangesSince(ctx.Account.ID, since, limit)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"changes": docs,
		"cursor":  cursor,
		"hasMore": hasMore,
	})
}

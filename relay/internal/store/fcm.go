package store

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"time"
)

type FCMRecord struct {
	PhoneID   string    `json:"phoneId"`
	Token     string    `json:"token"`
	UpdatedAt time.Time `json:"updatedAt"`
}

type FCMStore struct {
	mu      sync.RWMutex
	path    string
	records map[string]FCMRecord
}

func NewFCMStore(path string) (*FCMStore, error) {
	s := &FCMStore{
		path:    path,
		records: make(map[string]FCMRecord),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *FCMStore) Register(phoneID, token string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, hadPrev := s.records[phoneID]
	s.records[phoneID] = FCMRecord{
		PhoneID:   phoneID,
		Token:     token,
		UpdatedAt: time.Now().UTC(),
	}
	if err := s.saveLocked(); err != nil {
		if hadPrev {
			s.records[phoneID] = prev
		} else {
			delete(s.records, phoneID)
		}
		return err
	}
	return nil
}

func (s *FCMStore) Unregister(phoneID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.records[phoneID]; !ok {
		return nil
	}
	prev := s.records[phoneID]
	delete(s.records, phoneID)
	if err := s.saveLocked(); err != nil {
		s.records[phoneID] = prev
		return err
	}
	return nil
}

func (s *FCMStore) Lookup(phoneID string) (string, bool) {
	s.mu.RLock()
	rec, ok := s.records[phoneID]
	s.mu.RUnlock()
	if !ok || rec.Token == "" {
		return "", false
	}
	return rec.Token, true
}

func (s *FCMStore) RemoveIfMatches(phoneID, token string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.records[phoneID]
	if !ok || rec.Token != token {
		return
	}
	delete(s.records, phoneID)
	_ = s.saveLocked()
}

func (s *FCMStore) load() error {
	if s.path == "" {
		return nil
	}
	data, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var list []FCMRecord
	if err := json.Unmarshal(data, &list); err != nil {
		return err
	}
	for _, r := range list {
		if r.PhoneID != "" && r.Token != "" {
			s.records[r.PhoneID] = r
		}
	}
	return nil
}

func (s *FCMStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	list := make([]FCMRecord, 0, len(s.records))
	for _, r := range s.records {
		list = append(list, r)
	}
	data, err := json.MarshalIndent(list, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".fcm-*.tmp")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	return os.Rename(tmpName, s.path)
}

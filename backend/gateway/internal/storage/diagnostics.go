package storage

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"time"
)

const diagnosticDailyBytes = 64 << 20
const diagnosticDailyFiles = 10000
const diagnosticRetention = 14 * 24 * time.Hour

var ErrDiagnosticQuota = errors.New("diagnostic journal daily quota reached")

func (s *Store) SaveDiagnostics(now time.Time, key string, data []byte) error {
	s.diagnosticMu.Lock()
	defer s.diagnosticMu.Unlock()

	day := now.UTC().Format(time.DateOnly)
	dir := filepath.Join(s.dir, "diagnostics", day)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	digest := sha256.Sum256([]byte(key))
	path := filepath.Join(dir, hex.EncodeToString(digest[:])+".json")
	if _, err := os.Stat(path); err == nil {
		return nil
	} else if !errors.Is(err, fs.ErrNotExist) {
		return err
	}
	if s.diagnosticDay != day {
		files, err := os.ReadDir(dir)
		if err != nil {
			return err
		}
		var size int64
		count := 0
		for _, file := range files {
			if file.Type().IsRegular() {
				info, err := file.Info()
				if err != nil {
					return err
				}
				size += info.Size()
				count++
			}
		}
		s.diagnosticDay, s.diagnosticBytes, s.diagnosticFiles = day, size, count
	}
	if s.diagnosticBytes+int64(len(data)) > diagnosticDailyBytes || s.diagnosticFiles >= diagnosticDailyFiles {
		return ErrDiagnosticQuota
	}
	file, err := os.CreateTemp(dir, ".batch-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if _, err := file.Write(data); err != nil {
		_ = file.Close()
		return err
	}
	if err := file.Sync(); err != nil {
		_ = file.Close()
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	if err := os.Rename(file.Name(), path); err != nil {
		return err
	}
	s.diagnosticBytes += int64(len(data))
	s.diagnosticFiles++
	parent, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer parent.Close()
	return parent.Sync()
}

func (s *Store) CleanupOldDiagnostics(now time.Time) error {
	s.diagnosticMu.Lock()
	defer s.diagnosticMu.Unlock()

	root := filepath.Join(s.dir, "diagnostics")
	entries, err := os.ReadDir(root)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	cutoff := now.UTC().Add(-diagnosticRetention).Format(time.DateOnly)
	for _, entry := range entries {
		_, parseErr := time.Parse(time.DateOnly, entry.Name())
		if entry.IsDir() && parseErr == nil && entry.Name() < cutoff {
			if err := os.RemoveAll(filepath.Join(root, entry.Name())); err != nil {
				return err
			}
		}
	}
	return nil
}

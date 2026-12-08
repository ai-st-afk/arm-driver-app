package storage

import (
	"errors"
	"os"
	"path/filepath"
	"time"
)

type Installation struct {
	DeviceID     string     `json:"device_id"`
	DriverID     string     `json:"driver_id,omitempty"`
	PackageName  string     `json:"package_name,omitempty"`
	Version      string     `json:"version,omitempty"`
	VersionCode  int        `json:"version_code,omitempty"`
	Manufacturer string     `json:"manufacturer,omitempty"`
	Model        string     `json:"model,omitempty"`
	AndroidAPI   int        `json:"android_api,omitempty"`
	LastSeen     time.Time  `json:"last_seen"`
	VersionSeen  *time.Time `json:"version_seen,omitempty"`
}

func (s *Store) SaveInstallation(installation Installation, now time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	installations, err := s.loadInstallations()
	if err != nil {
		return err
	}
	for id, entry := range installations {
		if entry.LastSeen.Before(now.AddDate(0, 0, -90)) {
			delete(installations, id)
		}
	}
	if previous, ok := installations[installation.DeviceID]; ok {
		if now.Before(previous.LastSeen) {
			return nil
		}
	} else if len(installations) >= 4096 {
		return errors.New("installation registry full")
	}
	installation.LastSeen = now
	installation.VersionSeen = &now
	installations[installation.DeviceID] = installation
	return writeJSONMode(filepath.Join(s.dir, "installations.json"), installations, 0o600)
}

func (s *Store) ListInstallations() ([]Installation, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	installations, err := s.loadInstallations()
	if err != nil {
		return nil, err
	}
	registry, err := s.loadDevices()
	if err != nil {
		return nil, err
	}
	for _, dev := range registry {
		if dev.DeviceID == "" {
			continue
		}
		previous := installations[dev.DeviceID]
		if dev.UpdatedAt.After(previous.LastSeen) {
			previous.DeviceID = dev.DeviceID
			previous.DriverID = dev.DriverID
			previous.LastSeen = dev.UpdatedAt
			installations[dev.DeviceID] = previous
		}
	}
	result := make([]Installation, 0, len(installations))
	for _, item := range installations {
		result = append(result, item)
	}
	return result, nil
}

func (s *Store) loadInstallations() (map[string]Installation, error) {
	installations := make(map[string]Installation)
	err := readJSON(filepath.Join(s.dir, "installations.json"), &installations)
	if errors.Is(err, os.ErrNotExist) {
		return installations, nil
	}
	return installations, err
}

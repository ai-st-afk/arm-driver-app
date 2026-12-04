package storage

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"time"
)

const VehiclePhotoRecoveriesFile = "vehicle-photo-recoveries.json"

type vehiclePhotoRecovery struct {
	AssignmentID string    `json:"assignment_id"`
	DriverID     string    `json:"driver_id"`
	KeysIssuedAt time.Time `json:"keys_issued_at"`
	PhotoIDs     []string  `json:"photo_ids"`
}

// HasVehicleKeysRecovery checks an operator-verified set against the
// existing transport receipts. It does not create photos or 1C events.
func (s *Store) HasVehicleKeysRecovery(assignmentID, driverID, issuedAt string) (bool, error) {
	issued, err := time.Parse(time.RFC3339, issuedAt)
	if err != nil {
		return false, nil
	}
	file, err := os.Open(filepath.Join(s.dir, VehiclePhotoRecoveriesFile))
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	defer file.Close()
	const maxFileSize = 64 << 10
	raw, err := io.ReadAll(io.LimitReader(file, maxFileSize+1))
	if err != nil {
		return false, err
	}
	if len(raw) > maxFileSize {
		return false, errors.New("vehicle photo recovery file too large")
	}
	var records []vehiclePhotoRecovery
	if err := json.Unmarshal(raw, &records); err != nil {
		return false, err
	}
	for _, record := range records {
		if record.AssignmentID == assignmentID && record.DriverID == driverID && record.KeysIssuedAt.Equal(issued) {
			return s.verifyVehiclePhotoReceipts(record)
		}
	}
	return false, nil
}

func (s *Store) verifyVehiclePhotoReceipts(record vehiclePhotoRecovery) (bool, error) {
	if len(record.PhotoIDs) != 4 {
		return false, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	index, err := s.loadDocuments()
	if err != nil {
		return false, err
	}
	seen := make(map[string]bool, len(record.PhotoIDs))
	for _, id := range record.PhotoIDs {
		doc, ok := index.Documents[id]
		if !ok || seen[id] || doc.DeliveredAt == nil || doc.DeliveredAt.IsZero() ||
			doc.AssignmentID != record.AssignmentID || doc.DriverID != record.DriverID ||
			doc.TripID != "" || doc.ReceivedAt.Before(record.KeysIssuedAt) {
			return false, nil
		}
		seen[id] = true
	}
	return true, nil
}

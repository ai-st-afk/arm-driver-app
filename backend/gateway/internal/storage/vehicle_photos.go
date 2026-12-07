package storage

type VehiclePhotoScope struct {
	AssignmentID string
	VehicleID    string
	KeysIssuedAt string
}

type VehiclePhotoCounts struct {
	Keys  int
	Medic int
}

// DeliveredVehiclePhotos counts distinct sides per vehicle and key issuance.
// Older documents lack receipts and don't change the completeness of a set.
func (s *Store) DeliveredVehiclePhotos(driverID string) (map[VehiclePhotoScope]VehiclePhotoCounts, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	index, err := s.loadDocuments()
	if err != nil {
		return nil, err
	}
	type sets struct {
		keys  map[string]bool
		medic map[string]bool
	}
	grouped := map[VehiclePhotoScope]sets{}
	for _, doc := range index.Documents {
		receipt := doc.VehiclePhoto
		if receipt == nil || doc.DeliveredAt == nil || doc.DriverID != driverID || doc.TripID != "" {
			continue
		}
		scope := VehiclePhotoScope{doc.AssignmentID, receipt.VehicleID, receipt.KeysIssuedAt}
		sides, ok := grouped[scope]
		if !ok {
			sides = sets{keys: map[string]bool{}, medic: map[string]bool{}}
			grouped[scope] = sides
		}
		switch receipt.Kind {
		case "vehicle_keys":
			sides.keys[receipt.Side] = true
		case "vehicle_medic":
			sides.medic[receipt.Side] = true
		}
	}
	counts := make(map[VehiclePhotoScope]VehiclePhotoCounts, len(grouped))
	for scope, sides := range grouped {
		counts[scope] = VehiclePhotoCounts{Keys: len(sides.keys), Medic: len(sides.medic)}
	}
	return counts, nil
}

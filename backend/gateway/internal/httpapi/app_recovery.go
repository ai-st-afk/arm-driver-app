package httpapi

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"slices"
)

const appRecoveryFile = "legacy-app-recovery.json"

var productionVersion = regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+$`)

type legacyAppRecovery struct {
	DeviceIDs []string           `json:"device_ids"`
	Release   appVersionResponse `json:"release"`
}

func (s *Server) recoveryAppVersion(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if s.cfg.IsolatedTestReleasesDir == "" {
		writeJSONError(w, http.StatusNotFound, "no_recovery", "восстановление отключено")
		return
	}
	if s.cfg.MobileToken == "" || !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	deviceID := r.URL.Query().Get("device_id")
	if !guidPattern.MatchString(deviceID) {
		writeJSONError(w, http.StatusBadRequest, "invalid_device", "некорректный device_id")
		return
	}
	raw, err := os.ReadFile(filepath.Join(s.cfg.DataDir, appRecoveryFile))
	var config legacyAppRecovery
	if err == nil {
		err = json.Unmarshal(raw, &config)
	}
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		s.logger.ErrorContext(r.Context(), "legacy app recovery configuration read failed", "error", err)
		writeJSONError(w, http.StatusInternalServerError, "internal_error", "не удалось прочитать данные восстановления")
		return
	}
	if !slices.Contains(config.DeviceIDs, deviceID) {
		writeJSONError(w, http.StatusNotFound, "no_recovery", "восстановление для устройства не назначено")
		return
	}
	release := config.Release
	digest, err := hex.DecodeString(release.SHA256)
	if err != nil || len(digest) != 32 || release.VersionCode <= 0 ||
		release.Size <= 0 || !productionVersion.MatchString(release.VersionName) {
		writeJSONError(w, http.StatusInternalServerError, "invalid_recovery", "некорректный манифест восстановления")
		return
	}
	writeJSON(w, http.StatusOK, release)
}

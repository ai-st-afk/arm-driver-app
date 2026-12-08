package httpapi

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"regexp"
	"strings"
)

const apkChannelAsset = "assets/arm-driver-channel"
const testGatewayURL = "https://arm-driver.profstroy-services.ru/"
const prodGatewayURL = testGatewayURL + "prod/"
const maxAPKBytes = 64 << 20

var apkDexName = regexp.MustCompile(`^classes[0-9]*\.dex$`)

type verifiedAPK struct {
	info     os.FileInfo
	manifest releaseManifest
	appID    string
}

func (s *Server) openVerifiedAPK(path, appID string, manifest releaseManifest) (*os.File, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	if err := s.verifyAPK(file, appID, manifest); err != nil {
		file.Close()
		return nil, err
	}
	return file, nil
}

func (s *Server) verifyAPK(file *os.File, appID string, manifest releaseManifest) error {
	info, err := file.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() != manifest.Size || info.Size() > maxAPKBytes {
		return errors.New("размер APK не соответствует манифесту")
	}
	s.appReleaseMu.Lock()
	defer s.appReleaseMu.Unlock()
	prev := s.verifiedAPK
	if prev.info != nil && os.SameFile(prev.info, info) && prev.info.ModTime().Equal(info.ModTime()) &&
		prev.manifest == manifest && prev.appID == appID {
		return nil
	}

	digest := sha256.New()
	if _, err := io.Copy(digest, io.NewSectionReader(file, 0, info.Size())); err != nil {
		return err
	}
	if !strings.EqualFold(hex.EncodeToString(digest.Sum(nil)), manifest.SHA256) {
		return errors.New("контрольная сумма APK не соответствует манифесту")
	}
	archive, err := zip.NewReader(file, info.Size())
	if err != nil {
		return err
	}
	legacyProduction := appID == productionAppID && strings.EqualFold(manifest.SHA256, s.cfg.LegacyProductionAPK)
	if err := verifyAPKChannel(archive, appID, manifest.VersionName, legacyProduction); err != nil {
		return err
	}
	s.verifiedAPK = verifiedAPK{info, manifest, appID}
	return nil
}

func verifyAPKChannel(archive *zip.Reader, appID, version string, legacyProduction bool) error {
	expectedURL, otherURL := prodGatewayURL, testGatewayURL
	if appID == testAppID {
		expectedURL, otherURL = testGatewayURL, prodGatewayURL
	}
	hasMarker, hasURL, hasVersion := false, false, false
	for _, entry := range archive.File {
		switch {
		case entry.Name == apkChannelAsset:
			if hasMarker {
				return errors.New("повторный маркер контура в APK")
			}
			marker, err := readAPKEntry(entry, 128)
			if err != nil || strings.TrimSpace(string(marker)) != appID {
				return errors.New("маркер контура APK не соответствует шлюзу")
			}
			hasMarker = true
		case apkDexName.MatchString(entry.Name):
			dex, err := readAPKEntry(entry, maxAPKBytes)
			if err != nil {
				return err
			}
			if bytes.Contains(dex, []byte(otherURL+"\x00")) {
				return errors.New("в APK скомпилирован адрес другого контура")
			}
			hasURL = hasURL || bytes.Contains(dex, []byte(expectedURL+"\x00"))
			hasVersion = hasVersion || bytes.Contains(dex, []byte(version+"\x00"))
		}
	}
	if (!hasMarker && !legacyProduction) || !hasURL || !hasVersion {
		return errors.New("не удалось подтвердить контур и версию по содержимому APK")
	}
	return nil
}

func readAPKEntry(entry *zip.File, limit int64) ([]byte, error) {
	if entry.UncompressedSize64 > uint64(limit) {
		return nil, errors.New("размер компонента APK превышает допустимый")
	}
	reader, err := entry.Open()
	if err != nil {
		return nil, err
	}
	defer reader.Close()
	data, err := io.ReadAll(io.LimitReader(reader, limit+1))
	if int64(len(data)) > limit {
		return nil, errors.New("размер компонента APK превышает допустимый")
	}
	return data, err
}

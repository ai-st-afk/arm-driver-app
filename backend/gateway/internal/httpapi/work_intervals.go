package httpapi

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

func workEventType(kind string) bool {
	return kind == "НачалоСмены" || kind == "ПриостановкаСмены" || kind == "ВозобновлениеСмены"
}

func validateWorkIntervals(a assignmentXML) error {
	switch a.WorkState {
	case "":
		if len(a.WorkIntervals) != 0 || a.WorkAction != nil {
			return fmt.Errorf("для интервалов необходимо СостояниеРаботы")
		}
	case "ОжидаетНачала", "ВРаботе", "Приостановлена", "РаботаЗавершена":
		if a.LoadingTask != nil {
			return fmt.Errorf("задача погрузки не поддерживает интервалы работы")
		}
	default:
		return fmt.Errorf("неизвестное СостояниеРаботы %q", a.WorkState)
	}
	ids := make(map[string]bool, len(a.WorkIntervals))
	for _, interval := range a.WorkIntervals {
		id := strings.ToLower(interval.ID)
		if !guidPattern.MatchString(id) || ids[id] {
			return fmt.Errorf("некорректный или повторный GUID интервала %q", interval.ID)
		}
		ids[id] = true
		switch interval.State {
		case "Запланирован", "ВРаботе", "Завершён", "Завершен":
		default:
			return fmt.Errorf("неизвестное состояние интервала %q", interval.State)
		}
		for _, stamp := range []string{interval.PlanStart, interval.PlanEnd, interval.ActualStart, interval.ActualEnd} {
			if stamp != "" {
				if _, err := time.Parse(time.RFC3339, stamp); err != nil {
					return fmt.Errorf("некорректное время интервала: %w", err)
				}
			}
		}
	}
	for _, trip := range a.Trips {
		if trip.WorkIntervalID != "" && !ids[strings.ToLower(trip.WorkIntervalID)] {
			return fmt.Errorf("ездка %s ссылается на неизвестный интервал", trip.ID)
		}
	}
	if action := a.WorkAction; action != nil && action.IntervalID != "" && !ids[strings.ToLower(action.IntervalID)] {
		return fmt.Errorf("ДействиеРаботы ссылается на неизвестный интервал")
	}
	return nil
}

type workResultVersion struct {
	ID      string `json:"dispatchId"`
	Version int    `json:"version"`
}

type workResultError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

type workResult struct {
	EventID   string              `json:"eventId"`
	EventType string              `json:"eventType"`
	Status    string              `json:"status"`
	Versions  []workResultVersion `json:"dispatchVersions,omitempty"`
	Error     *workResultError    `json:"error,omitempty"`
}

func (result workResult) validFor(id string) bool {
	if !strings.EqualFold(result.EventID, id) || !workEventType(result.EventType) {
		return false
	}
	switch result.Status {
	case "ВОбработке":
		return true
	case "Отклонено":
		return result.Error != nil && (result.Error.Message != "" || result.Error.Code != "")
	case "Применено":
		if len(result.Versions) == 0 {
			return false
		}
		for _, version := range result.Versions {
			if !guidPattern.MatchString(version.ID) || version.Version <= 0 {
				return false
			}
		}
		return true
	}
	return false
}

func (s *Server) workEventResult(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !s.authorizedMobile(r) {
		writeJSONError(w, http.StatusUnauthorized, "unauthorized", "неверный X-Auth-Token")
		return
	}
	id := r.PathValue("id")
	if !guidPattern.MatchString(id) {
		writeJSONError(w, http.StatusBadRequest, "validation_error", "ожидается GUID события")
		return
	}
	if s.cfg.OneCEventsURL == "" {
		writeJSONError(w, http.StatusServiceUnavailable, "one_c_not_configured", "адрес событий 1С не задан")
		return
	}
	oneCRequest, err := http.NewRequestWithContext(r.Context(), http.MethodGet,
		strings.TrimRight(s.cfg.OneCEventsURL, "/")+"/"+id+"/result", nil)
	if err != nil {
		writeJSONError(w, http.StatusBadGateway, "one_c_unavailable", "некорректный адрес событий 1С")
		return
	}
	oneCRequest.Header.Set("Accept", "application/json")
	if s.cfg.OneCToken != "" {
		oneCRequest.Header.Set("X-Auth-Token", s.cfg.OneCToken)
	}
	if s.cfg.OneCUsername != "" || s.cfg.OneCPassword != "" {
		oneCRequest.SetBasicAuth(s.cfg.OneCUsername, s.cfg.OneCPassword)
	}
	resp, err := s.client.Do(oneCRequest)
	if err != nil {
		s.logger.WarnContext(r.Context(), "1c work result unavailable", "event", id, "error", err)
		writeJSONError(w, http.StatusBadGateway, "one_c_unavailable", "не удалось получить результат обработки в 1С")
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusNotFound {
		writeJSONError(w, http.StatusNotFound, "work_result_not_found", "результат события пока недоступен")
		return
	}
	var result workResult
	if resp.StatusCode != http.StatusOK ||
		json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&result) != nil || !result.validFor(id) {
		s.logger.WarnContext(r.Context(), "invalid 1c work result", "event", id, "status", resp.StatusCode)
		writeJSONError(w, http.StatusBadGateway, "bad_one_c_response", "1С вернула некорректный результат события")
		return
	}
	writeJSON(w, http.StatusOK, result)
}

package httpapi

import (
	"errors"
	"fmt"
	"regexp"
	"strings"
	"time"
)

var (
	guidPattern      = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	photoKindPattern = regexp.MustCompile(`^[a-z_]{1,32}$`)
)

var assignmentLevelEvents = map[string]bool{
	"Ознакомление":       true,
	"НачалоСмены":        true,
	"ОкончаниеСмены":     true,
	"ПриостановкаСмены":  true,
	"ВозобновлениеСмены": true,
}

var tripLevelEvents = map[string]bool{
	"ПрибылНаПогрузку":  true,
	"ЗагрузилсяВПуть":   true,
	"ПрибылНаРазгрузку": true,
	"Разгрузился":       true,
	"Срыв":              true,
}

func validateAssignment(a assignmentXML) error {
	if a.ID == "" {
		return errors.New("пустой идентификатор разнарядки")
	}
	if a.Version <= 0 {
		return errors.New("версия разнарядки должна быть положительной")
	}
	if a.Driver.ID == "" {
		return errors.New("пустой идентификатор водителя")
	}
	if a.Trainee != nil && a.Trainee.ID == "" {
		return errors.New("пустой идентификатор стажёра")
	}
	for _, driver := range a.AdditionalDrivers {
		if !guidPattern.MatchString(driver.ID) {
			return errors.New("некорректный идентификатор дополнительного водителя")
		}
	}
	if a.Vehicle.ID == "" {
		return errors.New("пустой идентификатор машины")
	}
	if task := a.LoadingTask; task != nil {
		if !guidPattern.MatchString(task.SlotID) || !guidPattern.MatchString(task.AttemptID) || task.AttemptNumber <= 0 {
			return errors.New("задача погрузки: обязательны GUID слота, GUID попытки и положительный номер попытки")
		}
		if task.Role != "Исполнитель" && task.Role != "ВодительДоставки" {
			return fmt.Errorf("задача погрузки: неизвестная роль %q", task.Role)
		}
		if task.Role == "Исполнитель" && a.ID != task.AttemptID {
			return errors.New("задача погрузки исполнителя: GUID конверта должен совпадать с GUID попытки")
		}
		switch task.State {
		case "Назначена", "Погрузил", "НеВыполнил", "Отменена":
		default:
			return fmt.Errorf("задача погрузки: неизвестное состояние %q", task.State)
		}
		if len(a.Trips) != 0 || strings.TrimSpace(task.LoadPoint) == "" {
			return errors.New("задача погрузки: ожидаются пустые Ездки и пункт погрузки")
		}
		if task.State == "Назначена" && (task.Fact != "" || task.Reason != "") {
			return errors.New("назначенная задача погрузки не должна содержать факт или причину")
		}
		if task.State != "Назначена" {
			if _, err := time.Parse(time.RFC3339, task.Fact); err != nil {
				return fmt.Errorf("задача погрузки: некорректный Факт: %w", err)
			}
		}
		if task.State == "НеВыполнил" && strings.TrimSpace(task.Reason) == "" {
			return errors.New("задача погрузки: для НеВыполнил обязательна причина")
		}
		if len([]rune(task.Reason)) > 500 {
			return errors.New("задача погрузки: Причина длиннее 500 символов")
		}
	}
	if err := validateWorkIntervals(a); err != nil {
		return err
	}
	if a.DepartureDay != "" {
		if _, err := time.Parse(time.DateOnly, a.DepartureDay); err != nil {
			return fmt.Errorf("некорректная ДатаВыезда: %w", err)
		}
	}
	for _, flag := range []struct{ name, value, timestamp string }{
		{"КлючиПриняты", a.KeysAccepted, a.KeysAcceptedAt},
		{"СменаЗакрыта", a.ShiftClosed, a.ShiftClosedAt},
	} {
		if flag.value != "" && !strings.EqualFold(flag.value, "true") && !strings.EqualFold(flag.value, "false") {
			return fmt.Errorf("некорректный признак %s: %q", flag.name, flag.value)
		}
		if strings.EqualFold(flag.value, "true") && flag.timestamp == "" {
			return fmt.Errorf("для %s=true не передано время", flag.name)
		}
	}
	if a.ShiftStarted != "" && !strings.EqualFold(a.ShiftStarted, "true") && !strings.EqualFold(a.ShiftStarted, "false") {
		return fmt.Errorf("некорректный признак СменаНачата: %q", a.ShiftStarted)
	}
	if strings.EqualFold(a.Status, "Заменена") && (a.Replacement == nil || a.Replacement.ID == "") {
		return errors.New("для статуса Заменена не передана Замена/Идентификатор")
	}
	if a.Replacement != nil && a.Replacement.ID == "" {
		return errors.New("пустая Замена/Идентификатор")
	}
	if a.Basis != nil && a.Basis.ID == "" {
		return errors.New("пустое Основание/Идентификатор")
	}
	for _, value := range []struct {
		name string
		raw  string
	}{
		{name: "ПланВыезда", raw: a.PlanDepart},
		{name: "ПланВозврата", raw: a.PlanReturn},
		{name: "ВремяПриемаКлючей", raw: a.KeysAcceptedAt},
		{name: "ВремяЗакрытияСмены", raw: a.ShiftClosedAt},
		{name: "ВремяНачалаСмены", raw: a.ShiftStartedAt},
	} {
		if value.raw != "" {
			if _, err := time.Parse(time.RFC3339, value.raw); err != nil {
				return fmt.Errorf("некорректное время %s: %w", value.name, err)
			}
		}
	}
	for _, trip := range a.Trips {
		if trip.ID == "" {
			return errors.New("пустой идентификатор ездки")
		}
		if trip.Order <= 0 {
			return fmt.Errorf("ездка %s: порядок должен быть положительным", trip.ID)
		}
		if len([]rune(trip.CancelReason)) > 200 {
			return fmt.Errorf("ездка %s: ПричинаОтмены длиннее 200 символов", trip.ID)
		}
		if len([]rune(trip.DriverComment)) > 500 {
			return fmt.Errorf("ездка %s: КомментарийДляВодителя длиннее 500 символов", trip.ID)
		}
		if trip.CargoRaw != "" && !strings.EqualFold(trip.CargoRaw, "true") && !strings.EqualFold(trip.CargoRaw, "false") {
			return fmt.Errorf("ездка %s: некорректный признак ГрузВМашине: %q", trip.ID, trip.CargoRaw)
		}
		if trip.ReturnRaw != "" && !strings.EqualFold(trip.ReturnRaw, "true") && !strings.EqualFold(trip.ReturnRaw, "false") {
			return fmt.Errorf("ездка %s: некорректный признак Возврат: %q", trip.ID, trip.ReturnRaw)
		}
		if trip.NextStage != nil {
			switch *trip.NextStage {
			case "", "ПрибылНаПогрузку", "ЗагрузилсяВПуть", "ПрибылНаРазгрузку", "Разгрузился":
			default:
				return fmt.Errorf("ездка %s: неизвестный СледующийЭтап: %q", trip.ID, *trip.NextStage)
			}
			if *trip.NextStage == "" && trip.Status == "Назначена" &&
				(trip.Stages == nil || trip.Stages.Unloaded == "") {
				return fmt.Errorf("ездка %s: пустой СледующийЭтап у незавершённой ездки", trip.ID)
			}
		}
		for _, value := range []struct {
			name string
			raw  string
		}{
			{name: "ПланПогрузки", raw: trip.PlanLoad},
			{name: "ПланРазгрузки", raw: trip.PlanUnload},
		} {
			if value.raw != "" {
				if _, err := time.Parse(time.RFC3339, value.raw); err != nil {
					return fmt.Errorf("ездка %s: некорректное время %s: %w", trip.ID, value.name, err)
				}
			}
		}
		if trip.Stages != nil {
			if trip.Stages.LegacyAcceptedTask != nil {
				return fmt.Errorf("ездка %s: ПринялЗадание исключено из контракта", trip.ID)
			}
			for _, stage := range []struct{ name, raw string }{
				{"ПрибылНаПогрузку", trip.Stages.ArrivedLoad},
				{"ЗагрузилсяВПуть", trip.Stages.Loaded},
				{"ПрибылНаРазгрузку", trip.Stages.ArrivedUnload},
				{"Разгрузился", trip.Stages.Unloaded},
			} {
				if stage.raw != "" {
					if _, err := time.Parse(time.RFC3339, stage.raw); err != nil {
						return fmt.Errorf("ездка %s: некорректное время этапа %s: %w", trip.ID, stage.name, err)
					}
				}
			}
		}
	}
	return nil
}

func validateEvents(batch eventsXML) error {
	if len(batch.Events) == 0 {
		return errors.New("пустой список событий")
	}
	for _, event := range batch.Events {
		if event.ID == "" {
			return errors.New("пустой идентификатор события")
		}
		if event.DriverID == "" {
			return fmt.Errorf("событие %s: пустой водитель", event.ID)
		}
		if event.Assignment == "" {
			return fmt.Errorf("событие %s: пустая разнарядка", event.ID)
		}
		if _, err := time.Parse(time.RFC3339, event.Time); err != nil {
			return fmt.Errorf("событие %s: некорректное время: %w", event.ID, err)
		}
		if event.ReasonCode != "" && event.Type != "Срыв" {
			return fmt.Errorf("событие %s: КодПричины допустим только для Срыв", event.ID)
		}
		if event.WorkIntervalID != "" {
			if !guidPattern.MatchString(event.WorkIntervalID) || !guidPattern.MatchString(event.ID) || !workEventType(event.Type) {
				return fmt.Errorf("событие %s: некорректный ИнтервалРаботы", event.ID)
			}
		} else if event.Type == "ПриостановкаСмены" || event.Type == "ВозобновлениеСмены" {
			return fmt.Errorf("событие %s: обязателен ИнтервалРаботы", event.ID)
		}
		if event.Type == "ПогрузилДругуюМашину" || event.Type == "НеВыполнилПогрузку" {
			if !guidPattern.MatchString(event.SlotID) || event.TripID != "" {
				return fmt.Errorf("событие %s: для погрузки обязателен GUID слота и не заполняется Ездка", event.ID)
			}
			if event.Type == "НеВыполнилПогрузку" && (strings.TrimSpace(event.Reason) == "" || len([]rune(event.Reason)) > 500) {
				return fmt.Errorf("событие %s: для НеВыполнилПогрузку нужна Причина до 500 символов", event.ID)
			}
			if event.Type == "ПогрузилДругуюМашину" && event.Reason != "" {
				return fmt.Errorf("событие %s: для ПогрузилДругуюМашину Причина не заполняется", event.ID)
			}
			continue
		}
		if event.SlotID != "" {
			return fmt.Errorf("событие %s: Слот допустим только для отметки другой машины", event.ID)
		}
		if event.ReasonCode != "" && event.ReasonCode != "КлиентНеГотов" && event.ReasonCode != "Качество" && event.ReasonCode != "Прочее" {
			return fmt.Errorf("событие %s: неизвестный КодПричины: %q", event.ID, event.ReasonCode)
		}
		switch {
		case assignmentLevelEvents[event.Type]:
			if event.TripID != "" {
				return fmt.Errorf("событие %s: для %s не заполняется Ездка", event.ID, event.Type)
			}
		case tripLevelEvents[event.Type]:
			if event.TripID == "" {
				return fmt.Errorf("событие %s: для %s обязательна Ездка", event.ID, event.Type)
			}
			if event.Type == "Срыв" && strings.TrimSpace(event.Reason) == "" && strings.TrimSpace(event.Comment) == "" {
				return fmt.Errorf("событие %s: для Срыв обязательна Причина или Комментарий", event.ID)
			}
			if event.Type == "Срыв" && len([]rune(event.Reason)) > 200 {
				return fmt.Errorf("событие %s: Причина длиннее 200 символов", event.ID)
			}
		default:
			return fmt.Errorf("событие %s: неизвестный тип %s", event.ID, event.Type)
		}
	}
	return nil
}

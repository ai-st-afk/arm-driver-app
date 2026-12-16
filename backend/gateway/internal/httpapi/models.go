package httpapi

import "encoding/xml"

type assignmentXML struct {
	WorkState     string            `xml:"СостояниеРаботы"`
	WorkIntervals []workIntervalXML `xml:"ИнтервалыРаботы>Интервал"`
	WorkAction    *workActionXML    `xml:"ДействиеРаботы"`
	XMLName       xml.Name          `xml:"Разнарядка"`
	ID            string            `xml:"Идентификатор"`
	Version       int               `xml:"Версия"`
	Number        string            `xml:"Номер"`
	DepartureDay  string            `xml:"ДатаВыезда"`
	Status        string            `xml:"Статус"`
	CancelReason  string            `xml:"ПричинаОтмены"`
	PlanDepart    string            `xml:"ПланВыезда"`
	PlanReturn    string            `xml:"ПланВозврата"`
	// Строка, не bool — по тому же соображению, что и "принято" у событий
	// (resultXMLToJSON): свой явный разбор без риска, что encoding/xml
	// откажется парсить, если 1С отдаст регистр/формат не строго "true"/
	// "false". Старые разнарядки без этого элемента — пустая строка,
	// что ниже превращается в false (механик ключи не выдавал).
	KeysIssued        string             `xml:"КлючиВыданы"`
	KeysIssuedAt      string             `xml:"ВремяВыдачиКлючей"`
	KeysAccepted      string             `xml:"КлючиПриняты"`
	KeysAcceptedAt    string             `xml:"ВремяПриемаКлючей"`
	ShiftClosed       string             `xml:"СменаЗакрыта"`
	ShiftClosedAt     string             `xml:"ВремяЗакрытияСмены"`
	ShiftStarted      string             `xml:"СменаНачата"`
	ShiftStartedAt    string             `xml:"ВремяНачалаСмены"`
	Replacement       *assignmentLinkXML `xml:"Замена"`
	Basis             *assignmentLinkXML `xml:"Основание"`
	Driver            personXML          `xml:"Водитель"`
	Trainee           *personXML         `xml:"Стажер"`
	AdditionalDrivers []personXML        `xml:"ДополнительныеВодители>Участник"`
	LoadingTask       *loadingTaskXML    `xml:"ЗадачаПогрузки"`
	Vehicle           vehicleXML         `xml:"Машина"`
	Trips             []tripXML          `xml:"Ездки>Ездка"`
	ShiftTotal        *cargoTotalXML     `xml:"ИтогоЗаСмену"`
}

type workIntervalXML struct {
	ID          string `xml:"Идентификатор" json:"id"`
	State       string `xml:"Состояние" json:"state"`
	PlanStart   string `xml:"НачалоПлан" json:"plan_start,omitempty"`
	PlanEnd     string `xml:"ОкончаниеПлан" json:"plan_end,omitempty"`
	ActualStart string `xml:"НачалоФакт" json:"actual_start,omitempty"`
	ActualEnd   string `xml:"ОкончаниеФакт" json:"actual_end,omitempty"`
}

type workActionXML struct {
	Kind       string `xml:"Вид" json:"kind"`
	IntervalID string `xml:"ИнтервалРаботы" json:"interval_id,omitempty"`
	Allowed    bool   `xml:"Разрешено" json:"allowed"`
	ReasonCode string `xml:"КодПричины" json:"reason_code,omitempty"`
	Reason     string `xml:"ПричинаОжидания" json:"reason,omitempty"`
}

type loadingTaskXML struct {
	SlotID        string `xml:"Слот" json:"slot_id"`
	AttemptID     string `xml:"ИдентификаторПопытки" json:"attempt_id"`
	AttemptNumber int    `xml:"НомерПопытки" json:"attempt_number"`
	Role          string `xml:"Роль" json:"role"`
	State         string `xml:"Состояние" json:"state"`
	LoadPoint     string `xml:"ПунктПогрузки" json:"load_point"`
	Fact          string `xml:"Факт" json:"fact,omitempty"`
	Reason        string `xml:"Причина" json:"reason,omitempty"`
}

type assignmentLinkXML struct {
	ID     string `xml:"Идентификатор" json:"id"`
	Number string `xml:"Номер" json:"number,omitempty"`
}

type personXML struct {
	ID      string `xml:"Идентификатор" json:"id"`
	Name    string `xml:"ФИО" json:"name,omitempty"`
	StaffID string `xml:"ТабельныйНомер" json:"staff_id,omitempty"`
}

type vehicleXML struct {
	ID    string `xml:"Идентификатор" json:"id"`
	Name  string `xml:"Наименование" json:"name,omitempty"`
	Plate string `xml:"ГосНомер" json:"plate,omitempty"`
}

type trailerXML struct {
	ID    string `xml:"Идентификатор" json:"id,omitempty"`
	Plate string `xml:"ГосНомер" json:"plate,omitempty"`
}

type pointXML struct {
	Name    string `xml:"Наименование" json:"name,omitempty"`
	Address string `xml:"Адрес" json:"address,omitempty"`
}

type cargoXML struct {
	Composition string             `xml:"Состав" json:"composition,omitempty"`
	Quantity    string             `xml:"Количество" json:"quantity,omitempty"`
	Unit        string             `xml:"ЕдиницаИзмерения" json:"unit,omitempty"`
	Weight      string             `xml:"Вес" json:"weight,omitempty"`
	Volume      string             `xml:"Объем" json:"volume,omitempty"`
	Positions   *cargoPositionsXML `xml:"Позиции" json:"positions,omitempty"`
}

// Указатель на Позиции отличает старый пакет без блока от явно пустого
// нового: пустой блок нельзя заменять устаревшим Составом/Количеством.
type cargoPositionsXML struct {
	Items []cargoPositionXML `xml:"Позиция" json:"items,omitempty"`
}

type cargoPositionXML struct {
	ProductID string `xml:"НоменклатураИдентификатор" json:"product_id"`
	Name      string `xml:"Номенклатура" json:"name"`
	Unit      string `xml:"ЕдиницаИзмерения" json:"unit"`
	Quantity  string `xml:"Количество" json:"quantity"`
	Weight    string `xml:"Вес" json:"weight"`
	Volume    string `xml:"Объем" json:"volume"`
}

type cargoTotalXML struct {
	Positions cargoPositionsXML `xml:"Позиции" json:"positions"`
	Weight    string            `xml:"Вес" json:"weight"`
	Volume    string            `xml:"Объем" json:"volume"`
}

type tripContactXML struct {
	Purpose string            `xml:"Назначение" json:"purpose"`
	Role    string            `xml:"Роль" json:"role"`
	Name    string            `xml:"ФИО" json:"name"`
	Phones  []contactPhoneXML `xml:"Телефоны>Телефон" json:"phones,omitempty"`
}

type contactPhoneXML struct {
	Display string `xml:"Представление" json:"display"`
	Number  string `xml:"Номер" json:"number"`
}

type tripXML struct {
	WorkIntervalID string           `xml:"ИнтервалРаботы" json:"work_interval_id,omitempty"`
	ID             string           `xml:"Идентификатор" json:"id"`
	Order          int              `xml:"Порядок" json:"order"`
	Status         string           `xml:"Статус" json:"status"`
	CancelReason   string           `xml:"ПричинаОтмены" json:"cancel_reason,omitempty"`
	Customer       string           `xml:"Заказчик" json:"customer,omitempty"`
	DriverComment  string           `xml:"КомментарийДляВодителя" json:"driver_comment,omitempty"`
	BasisTripID    string           `xml:"ЕздкаОснование" json:"basis_trip_id,omitempty"`
	Stages         *tripStagesXML   `xml:"Этапы" json:"stages,omitempty"`
	CargoRaw       string           `xml:"ГрузВМашине" json:"-"`
	ReturnRaw      string           `xml:"Возврат" json:"-"`
	NextStage      *string          `xml:"СледующийЭтап" json:"next_stage,omitempty"`
	Trailer        trailerXML       `xml:"Прицеп" json:"trailer,omitempty"`
	LoadPoint      pointXML         `xml:"ПунктПогрузки" json:"load_point"`
	UnloadPoint    pointXML         `xml:"ПунктРазгрузки" json:"unload_point"`
	PlanLoad       string           `xml:"ПланПогрузки" json:"plan_load,omitempty"`
	PlanUnload     string           `xml:"ПланРазгрузки" json:"plan_unload,omitempty"`
	Cargo          cargoXML         `xml:"Груз" json:"cargo"`
	Contacts       []tripContactXML `xml:"Контакты>Контакт" json:"contacts,omitempty"`
}

type tripStagesXML struct {
	LegacyAcceptedTask *string `xml:"ПринялЗадание" json:"-"`
	ArrivedLoad        string  `xml:"ПрибылНаПогрузку" json:"arrived_load,omitempty"`
	Loaded             string  `xml:"ЗагрузилсяВПуть" json:"loaded,omitempty"`
	ArrivedUnload      string  `xml:"ПрибылНаРазгрузку" json:"arrived_unload,omitempty"`
	Unloaded           string  `xml:"Разгрузился" json:"unloaded,omitempty"`
}

type tripResponse struct {
	tripXML
	CargoInVehicle *bool `json:"cargo_in_vehicle,omitempty"`
	ReturnToDepot  *bool `json:"return_to_depot,omitempty"`
}

type eventsXML struct {
	XMLName xml.Name   `xml:"События"`
	Events  []eventXML `xml:"Событие"`
}

type eventXML struct {
	WorkIntervalID string     `xml:"ИнтервалРаботы,omitempty"`
	ID             string     `xml:"Идентификатор"`
	Type           string     `xml:"Тип"`
	DriverID       string     `xml:"Водитель"`
	Assignment     string     `xml:"Разнарядка"`
	TripID         string     `xml:"Ездка,omitempty"`
	SlotID         string     `xml:"Слот,omitempty"`
	Time           string     `xml:"Время"`
	Comment        string     `xml:"Комментарий"`
	Reason         string     `xml:"Причина,omitempty"`
	ReasonCode     string     `xml:"КодПричины,omitempty"`
	GeoTag         *geoTagXML `xml:"Геометка,omitempty"`
}

// geoTagXML — разовая метка в момент нажатия кнопки (не трекинг маршрута),
// контракт от 1С-разработчика (architecture.md §14, п.9, 2026-10-08).
// Широта/Долгота — строки, не float64: нужны ровно 6 знаков после точки,
// а обычное XML-маршалирование float этого не гарантирует (плавающая
// погрешность в хвосте). Указатель на весь блок — чтобы отсутствие метки
// не превращалось в <Геометка><Широта>0.000000</Широта>...</Геометка>:
// 1С прямо просит не слать 0,0 и не слать пустые элементы, если метки нет.
type geoTagXML struct {
	Latitude  string `xml:"Широта"`
	Longitude string `xml:"Долгота"`
	Accuracy  *int   `xml:"Точность,omitempty"`
	FixTime   string `xml:"ВремяОпределения,omitempty"`
}

type resultXML struct {
	XMLName xml.Name         `xml:"Результат"`
	Status  string           `xml:"статус,attr"`
	Events  []eventResultXML `xml:"Событие,omitempty"`
	Error   string           `xml:"ошибка,attr,omitempty"`
}

type eventResultXML struct {
	ID       string `xml:"ид,attr"`
	Accepted string `xml:"принято,attr"`
	Error    string `xml:"ошибка,attr,omitempty"`
}

// photoResultXML — ответ 1С на POST .../hs/prtr_driver/photo, отдельный
// контракт от событий (одна фотография на запрос, не пачка), см.
// docs/backend-api.md.
type photoResultXML struct {
	XMLName xml.Name `xml:"Результат"`
	ID      string   `xml:"ид,attr"`
	Status  string   `xml:"статус,attr"`
	Error   string   `xml:"ошибка,attr,omitempty"`
}

type assignmentsListResponse struct {
	Assignments []assignmentResponse `json:"assignments"`
}

type deviceXML struct {
	XMLName  xml.Name `xml:"Устройство"`
	DriverID string   `xml:"Водитель"`
	DeviceID string   `xml:"Идентификатор"`
	FCMToken string   `xml:"FCMТокен"`
}

type deviceRequest struct {
	DriverID        string `json:"driver_id"`
	DeviceID        string `json:"device_id"`
	FCMToken        string `json:"fcm_token"`
	TraineeView     bool   `json:"trainee_view,omitempty"`
	LoadingTaskView bool   `json:"loading_task_view,omitempty"`
}

type assignmentResponse struct {
	WorkState         string            `json:"work_state,omitempty"`
	WorkIntervals     []workIntervalXML `json:"work_intervals,omitempty"`
	WorkAction        *workActionXML    `json:"work_action,omitempty"`
	ID                string            `json:"id"`
	Version           int               `json:"version"`
	Number            string            `json:"number,omitempty"`
	DepartureDay      string            `json:"departure_day"`
	Status            string            `json:"status"`
	CancelReason      string            `json:"cancel_reason,omitempty"`
	Driver            personXML         `json:"driver"`
	Trainee           *personXML        `json:"trainee,omitempty"`
	AdditionalDrivers []personXML       `json:"additional_drivers,omitempty"`
	ViewerRole        string            `json:"viewer_role,omitempty"`
	LoadingTask       *loadingTaskXML   `json:"loading_task,omitempty"`
	Vehicle           vehicleXML        `json:"vehicle"`
	PlanDepart        string            `json:"plan_depart,omitempty"`
	PlanReturn        string            `json:"plan_return,omitempty"`
	// Механик выдал ключи — своим АРМ, отдельно от диспетчера. Без этого
	// "Начать смену" на телефоне недоступна (см. AGENTS.md).
	KeysIssued                  bool               `json:"keys_issued"`
	KeysIssuedAt                string             `json:"keys_issued_at,omitempty"`
	VehicleKeysPhotosConfirmed  bool               `json:"vehicle_keys_photos_confirmed,omitempty"`
	VehicleMedicPhotosConfirmed bool               `json:"vehicle_medic_photos_confirmed,omitempty"`
	KeysAccepted                bool               `json:"keys_accepted"`
	KeysAcceptedAt              string             `json:"keys_accepted_at,omitempty"`
	ShiftClosed                 bool               `json:"shift_closed"`
	ShiftClosedAt               string             `json:"shift_closed_at,omitempty"`
	ShiftStarted                bool               `json:"shift_started"`
	ShiftStartedAt              string             `json:"shift_started_at,omitempty"`
	Replacement                 *assignmentLinkXML `json:"replacement,omitempty"`
	Basis                       *assignmentLinkXML `json:"basis,omitempty"`
	Trips                       []tripResponse     `json:"trips"`
	ShiftTotal                  *cargoTotalXML     `json:"shift_total,omitempty"`
}

type eventsRequest struct {
	Events []eventRequest `json:"events"`
}

type eventRequest struct {
	WorkIntervalID string         `json:"work_interval_id,omitempty"`
	ID             string         `json:"id"`
	Type           string         `json:"type"`
	DriverID       string         `json:"driver_id"`
	AssignmentID   string         `json:"assignment_id"`
	TripID         string         `json:"trip_id,omitempty"`
	SlotID         string         `json:"slot_id,omitempty"`
	Time           string         `json:"time"`
	Comment        string         `json:"comment,omitempty"`
	Reason         string         `json:"reason,omitempty"`
	ReasonCode     string         `json:"reason_code,omitempty"`
	GeoTag         *geoTagRequest `json:"geo,omitempty"`
}

type geoTagRequest struct {
	Latitude  float64 `json:"latitude"`
	Longitude float64 `json:"longitude"`
	Accuracy  *int    `json:"accuracy,omitempty"`
	FixTime   string  `json:"fix_time,omitempty"`
}

type eventSendResponse struct {
	Status string                `json:"status"`
	Events []eventSendResultJSON `json:"events,omitempty"`
	Error  string                `json:"error,omitempty"`
}

type eventSendResultJSON struct {
	ID       string `json:"id"`
	Accepted bool   `json:"accepted"`
	Error    string `json:"error,omitempty"`
	// 1С в контракте события отдаёт только текст ошибки, без кода (см.
	// eventResultXML) — код здесь наш собственный, тот же "one_c_rejected",
	// что уже используют отказы фото (server.go), чтобы в приложении у
	// каждой причины "не отправлено" был код в скобках для диагностики.
	Code string `json:"code,omitempty"`
}

type driverResponse struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

type errorResponse struct {
	Error string `json:"error"`
	Code  string `json:"code"`
}

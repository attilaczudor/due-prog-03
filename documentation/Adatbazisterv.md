# Adatbázisterv – ReWear WMS (`due-prog-03`)

> Készítette: Czudor Attila (WY4IND) · Dunaújvárosi Egyetem, Programozás III. · 2026-12-14

[Projektterv](Projektterv.md) · [Programterv](Programterv.md) · [Adatbázisterv](Adatbazisterv.md) · [Kódelemzés](Kodelemzes.md)

## 1. Áttekintés

Az alkalmazás beágyazott SQLite adatbázist használ (`data/rewear-wms.db`), amelyet első indításkor
maga hoz létre a `src/main/resources/db/schema.sql` alapján. A séma 69 alkalmazástábla,
133 idegenkulcs-kapcsolat és 52 deklarált index; egy frissítési lépés további
indexet hoz létre, így 53 index a futó adatbázisban. Az idegenkulcs-ellenőrzés
(`PRAGMA foreign_keys = ON`) minden kapcsolatnál be van kapcsolva.

### 1.1 Tárolási konvenciók

| Adat | Tárolás | Indoklás |
| --- | --- | --- |
| Azonosító | `INTEGER PRIMARY KEY AUTOINCREMENT` | Stabil, újra nem használt kulcs |
| Pénzösszeg, árfolyam | `TEXT` pontos decimális alakban, `CHECK (... GLOB ...)` | Lebegőpontos kerekítési hiba kizárása |
| Tömeg | egész kilogramm vagy gramm | A mérleg pontossága; a válogatás grammban mér |
| Időpont | `TEXT`, ISO-8601 (`ÉÉÉÉ-HH-NNTÓÓ:PP:MM`) | Rendezhető, időzóna nélküli helyi idő |
| Logikai érték | `INTEGER` 0/1 `CHECK`-kel | Az SQLite-nak nincs külön logikai típusa |
| Felsorolás (állapot) | `TEXT` `CHECK (x IN (...))` | Olvasható és ellenőrzött érték |

## 2. Tartományok

| Tartomány | Táblák | Táblanevek |
| --- | ---: | --- |
| Rendszer és jogosultság | 9 | `app_settings`, `roles`, `users`, `role_module_permissions`, `schema_versions`, `devices`, `change_log`, `device_sync_state`, `sync_conflicts` |
| Kódtörzsek és raktárhelyek | 7 | `target_groups`, `garment_types`, `quality_grades`, `package_types`, `warehouse_locations`, `currencies`, `tax_types` |
| Készlet és mozgások | 7 | `inventory_packages`, `stock_movements`, `stocktake_sessions`, `stocktake_counts`, `putaway_exchange`, `putaway_peer`, `putaway_resolution` |
| Partnerek, rendelések | 6 | `customers`, `vat_checks`, `orders`, `order_items`, `order_requested_products`, `order_webshop_references` |
| Számlázás, pénzügy, NAV | 9 | `invoices`, `invoice_items`, `invoice_events`, `bank_accounts`, `bank_transactions`, `smart_folders`, `smart_folder_rules`, `nav_invoice_reports`, `nav_report_events` |
| Alapanyag és válogatás | 15 | `purchase_lots`, `purchase_lot_events`, `sorting_raw_lots`, `sorting_teams`, `sorting_team_members`, `sorting_team_helpers`, `sorting_requests`, `sorting_request_helpers`, `sorting_bags`, `grade_yield_baselines`, `grade_yield_baseline_shares`, `downtime_reasons`, `downtime_events`, `shift_handovers`, `shift_handover_issues` |
| Begyűjtés | 5 | `collection_vans`, `collection_containers`, `collection_runs`, `collection_stops`, `collection_run_payments` |
| Bér és beosztás | 5 | `rota_shifts`, `payroll_departments`, `payroll_worker_base`, `payroll_department_rates`, `payroll_shifts` |
| Kommunikáció | 6 | `emails`, `chat_rooms`, `chat_room_members`, `chat_messages`, `notifications`, `user_todos` |

## 3. ER-diagramok

A diagramok tartományonként mutatják a táblákat a kulcsoszlopaikkal (PK, FK, UK); a más tartományba
tartozó, hivatkozott táblák csak az elsődleges kulcsukkal szerepelnek. Az áttekinthetőség kedvéért a
`users` táblára mutató naplózó hivatkozások (például `created_by`, `registered_by`) csak a
rendszertartomány diagramján és a [táblakatalógusban](#8-táblakatalógus) jelennek meg; minden oszlop a
katalógusban található.

### 3.1 Rendszer és jogosultság

```mermaid
erDiagram
    roles ||--o{ users : "role_id"
    warehouse_locations ||--o{ users : "assigned_station_id"
    roles ||--o{ role_module_permissions : "role_id"
    devices ||--o{ change_log : "device_id"
    users ||--o{ change_log : "user_id"
    devices ||--o{ device_sync_state : "device_id"
    devices ||--o{ sync_conflicts : "our_device_id"
    users ||--o{ sync_conflicts : "our_user_id"
    devices ||--o{ sync_conflicts : "source_device_id"
    users ||--o{ sync_conflicts : "resolved_by"
    app_settings {
        text setting_key PK
    }
    change_log {
        integer id PK
        integer device_id FK
        integer user_id FK
    }
    device_sync_state {
        integer device_id PK
    }
    devices {
        integer id PK
        text name UK
    }
    role_module_permissions {
        integer role_id FK
    }
    roles {
        integer id PK
        text code UK
    }
    schema_versions {
        integer version PK
    }
    sync_conflicts {
        integer id PK
        integer our_device_id FK
        integer our_user_id FK
        integer source_device_id FK
        integer resolved_by FK
    }
    users {
        integer id PK
        text username UK
        integer role_id FK
        integer assigned_station_id FK
    }
    warehouse_locations {
        integer id PK
    }
```

### 3.2 Kódtörzsek és raktárhelyek

```mermaid
erDiagram
    currencies {
        integer id PK
        text code UK
    }
    garment_types {
        integer id PK
        text code UK
    }
    package_types {
        integer id PK
        text code UK
    }
    quality_grades {
        integer id PK
        text code UK
    }
    target_groups {
        integer id PK
        text code UK
    }
    tax_types {
        integer id PK
        text code UK
    }
    warehouse_locations {
        integer id PK
        text code UK
    }
```

### 3.3 Készlet és mozgások

```mermaid
erDiagram
    target_groups ||--o{ inventory_packages : "target_group_id"
    garment_types ||--o{ inventory_packages : "garment_type_id"
    quality_grades ||--o{ inventory_packages : "quality_grade_id"
    package_types ||--o{ inventory_packages : "package_type_id"
    warehouse_locations ||--o{ inventory_packages : "location_id"
    inventory_packages ||--o{ stock_movements : "package_id"
    warehouse_locations ||--o{ stock_movements : "from_location_id"
    warehouse_locations ||--o{ stock_movements : "to_location_id"
    warehouse_locations ||--o{ stocktake_sessions : "scope_location_id"
    stocktake_sessions ||--o{ stocktake_counts : "session_id"
    inventory_packages ||--o{ stocktake_counts : "package_id"
    warehouse_locations ||--o{ stocktake_counts : "expected_location_id"
    warehouse_locations ||--o{ stocktake_counts : "found_location_id"
    putaway_exchange ||--o{ putaway_resolution : "receipt_id"
    garment_types {
        integer id PK
    }
    inventory_packages {
        integer id PK
        text qr_code UK
        integer target_group_id FK
        integer garment_type_id FK
        integer quality_grade_id FK
        integer package_type_id FK
        integer location_id FK
        integer created_by FK
    }
    package_types {
        integer id PK
    }
    putaway_exchange {
        integer id PK
        integer received_by FK
    }
    putaway_peer {
    }
    putaway_resolution {
        integer receipt_id PK
        integer resolved_by FK
    }
    quality_grades {
        integer id PK
    }
    stock_movements {
        integer id PK
        integer package_id FK
        integer from_location_id FK
        integer to_location_id FK
        integer user_id FK
    }
    stocktake_counts {
        integer id PK
        integer session_id FK
        integer package_id FK
        integer expected_location_id FK
        integer found_location_id FK
        integer counted_by FK
    }
    stocktake_sessions {
        integer id PK
        integer scope_location_id FK
        integer started_by FK
        integer closed_by FK
    }
    target_groups {
        integer id PK
    }
    warehouse_locations {
        integer id PK
    }
```

### 3.4 Partnerek, rendelések

```mermaid
erDiagram
    customers ||--o{ vat_checks : "customer_id"
    customers ||--o{ orders : "customer_id"
    warehouse_locations ||--o{ orders : "dispatch_location_id"
    orders ||--o{ order_items : "order_id"
    inventory_packages ||--o{ order_items : "package_id"
    orders ||--o{ order_requested_products : "order_id"
    target_groups ||--o{ order_requested_products : "target_group_id"
    garment_types ||--o{ order_requested_products : "garment_type_id"
    quality_grades ||--o{ order_requested_products : "quality_grade_id"
    package_types ||--o{ order_requested_products : "package_type_id"
    orders ||--o{ order_webshop_references : "order_id"
    customers {
        integer id PK
    }
    garment_types {
        integer id PK
    }
    inventory_packages {
        integer id PK
    }
    order_items {
        integer id PK
        integer order_id FK
        integer package_id FK
    }
    order_requested_products {
        integer id PK
        integer order_id FK
        integer target_group_id FK
        integer garment_type_id FK
        integer quality_grade_id FK
        integer package_type_id FK
    }
    order_webshop_references {
        integer order_id PK
    }
    orders {
        integer id PK
        text order_number UK
        integer customer_id FK
        integer created_by FK
        integer assigned_forklift_id FK
        integer dispatch_location_id FK
    }
    package_types {
        integer id PK
    }
    quality_grades {
        integer id PK
    }
    target_groups {
        integer id PK
    }
    vat_checks {
        integer id PK
        integer customer_id FK
    }
    warehouse_locations {
        integer id PK
    }
```

### 3.5 Számlázás, pénzügy, NAV

```mermaid
erDiagram
    invoices ||--o{ invoices : "credit_for_invoice_id"
    orders ||--o{ invoices : "order_id"
    customers ||--o{ invoices : "customer_id"
    invoices ||--o{ invoice_items : "advance_invoice_id"
    invoices ||--o{ invoice_items : "invoice_id"
    invoices ||--o{ invoice_events : "invoice_id"
    currencies ||--o{ bank_accounts : "currency"
    bank_accounts ||--o{ bank_transactions : "account_id"
    smart_folders ||--o{ smart_folder_rules : "folder_id"
    invoices ||--o{ nav_invoice_reports : "invoice_id"
    nav_invoice_reports ||--o{ nav_report_events : "report_id"
    bank_accounts {
        integer id PK
        text currency FK
    }
    bank_transactions {
        integer id PK
        integer account_id FK
    }
    currencies {
        integer id PK
    }
    customers {
        integer id PK
    }
    invoice_events {
        integer id PK
        integer invoice_id FK
        integer user_id FK
    }
    invoice_items {
        integer id PK
        integer invoice_id FK
        integer advance_invoice_id FK
    }
    invoices {
        integer id PK
        text invoice_number UK
        integer order_id FK
        integer customer_id FK
        integer credit_for_invoice_id FK
        integer created_by FK
    }
    nav_invoice_reports {
        integer id PK
        integer invoice_id FK
    }
    nav_report_events {
        integer id PK
        integer report_id FK
        integer created_by FK
    }
    orders {
        integer id PK
    }
    smart_folder_rules {
        integer folder_id FK
    }
    smart_folders {
        integer id PK
        integer owner_user_id FK
    }
```

### 3.6 Alapanyag és válogatás

```mermaid
erDiagram
    customers ||--o{ purchase_lots : "supplier_id"
    invoices ||--o{ purchase_lots : "invoice_id"
    purchase_lots ||--o{ purchase_lot_events : "lot_id"
    warehouse_locations ||--o{ sorting_raw_lots : "location_id"
    purchase_lots ||--o{ sorting_raw_lots : "purchase_lot_id"
    warehouse_locations ||--o{ sorting_teams : "station_id"
    sorting_teams ||--o{ sorting_team_members : "team_id"
    sorting_teams ||--o{ sorting_team_helpers : "team_id"
    sorting_teams ||--o{ sorting_requests : "team_id"
    warehouse_locations ||--o{ sorting_requests : "station_id"
    sorting_raw_lots ||--o{ sorting_requests : "requested_lot_id"
    sorting_raw_lots ||--o{ sorting_requests : "lot_id"
    sorting_requests ||--o{ sorting_request_helpers : "request_id"
    sorting_requests ||--o{ sorting_bags : "request_id"
    target_groups ||--o{ sorting_bags : "target_group_id"
    garment_types ||--o{ sorting_bags : "garment_type_id"
    quality_grades ||--o{ sorting_bags : "quality_grade_id"
    package_types ||--o{ sorting_bags : "package_type_id"
    inventory_packages ||--o{ sorting_bags : "inventory_package_id"
    grade_yield_baselines ||--o{ grade_yield_baseline_shares : "baseline_id"
    quality_grades ||--o{ grade_yield_baseline_shares : "quality_grade_id"
    customers {
        integer id PK
    }
    garment_types {
        integer id PK
    }
    grade_yield_baseline_shares {
        integer baseline_id FK
        integer quality_grade_id FK
    }
    grade_yield_baselines {
        integer id PK
        integer captured_by FK
    }
    inventory_packages {
        integer id PK
    }
    invoices {
        integer id PK
    }
    package_types {
        integer id PK
    }
    purchase_lot_events {
        integer id PK
        integer lot_id FK
        integer created_by FK
    }
    purchase_lots {
        integer id PK
        text reference UK
        integer supplier_id FK
        integer assessed_by FK
        integer invoice_id FK
        integer received_by FK
    }
    quality_grades {
        integer id PK
    }
    sorting_bags {
        integer id PK
        integer request_id FK
        integer target_group_id FK
        integer garment_type_id FK
        integer quality_grade_id FK
        integer package_type_id FK
        integer packed_by FK
        integer inventory_package_id FK
        integer registered_by FK
    }
    sorting_raw_lots {
        integer id PK
        text reference UK
        integer location_id FK
        integer purchase_lot_id FK
        integer received_by FK
    }
    sorting_request_helpers {
        integer request_id FK
        integer helper_id FK
    }
    sorting_requests {
        integer id PK
        integer sorter_id FK
        integer team_id FK
        integer driver_id FK
        integer station_id FK
        integer requested_lot_id FK
        integer lot_id FK
    }
    sorting_team_helpers {
        integer team_id FK
        integer helper_id FK
    }
    sorting_team_members {
        integer sorter_id PK
        integer team_id FK
    }
    sorting_teams {
        integer id PK
        text name UK
        integer driver_id FK
        integer station_id FK
    }
    target_groups {
        integer id PK
    }
    warehouse_locations {
        integer id PK
    }
```

Állásidő és műszakátadás:

```mermaid
erDiagram
    sorting_teams ||--o{ downtime_events : "team_id"
    warehouse_locations ||--o{ downtime_events : "station_id"
    downtime_reasons ||--o{ downtime_events : "reason_id"
    downtime_reasons ||--o{ shift_handovers : "primary_cause_reason_id"
    shift_handovers ||--o{ shift_handover_issues : "handover_id"
    downtime_events {
        integer id PK
        integer team_id FK
        integer sorter_id FK
        integer station_id FK
        integer reason_id FK
        integer opened_by FK
        integer closed_by FK
    }
    downtime_reasons {
        integer id PK
        text code UK
        integer created_by FK
    }
    shift_handover_issues {
        integer id PK
        integer handover_id FK
        integer owner_id FK
        integer escalated_to FK
        integer resolved_by FK
    }
    shift_handovers {
        integer id PK
        integer outgoing_by FK
        integer primary_cause_reason_id FK
        integer acknowledged_by FK
    }
    sorting_teams {
        integer id PK
    }
    warehouse_locations {
        integer id PK
    }
```

### 3.7 Begyűjtés

```mermaid
erDiagram
    collection_vans ||--o{ collection_runs : "van_id"
    collection_runs ||--o{ collection_stops : "run_id"
    collection_containers ||--o{ collection_stops : "container_id"
    collection_stops ||--o{ collection_run_payments : "stop_id"
    collection_containers {
        integer id PK
        text code UK
        integer driver_id FK
    }
    collection_run_payments {
        integer id PK
        integer stop_id FK
    }
    collection_runs {
        integer id PK
        integer driver_id FK
        integer van_id FK
    }
    collection_stops {
        integer id PK
        integer run_id FK
        integer container_id FK
    }
    collection_vans {
        integer id PK
        text plate UK
    }
```

### 3.8 Bér és beosztás

```mermaid
erDiagram
    sorting_teams ||--o{ payroll_departments : "sorting_team_id"
    payroll_departments ||--o{ payroll_department_rates : "department_id"
    roles ||--o{ payroll_department_rates : "role_code"
    payroll_departments ||--o{ payroll_shifts : "department_id"
    roles ||--o{ payroll_shifts : "role_code"
    payroll_department_rates {
        integer department_id FK
        text role_code FK
        integer changed_by FK
    }
    payroll_departments {
        integer id PK
        text name UK
        integer sorting_team_id FK
    }
    payroll_shifts {
        integer id PK
        integer worker_id FK
        integer department_id FK
        text role_code FK
        integer saved_by FK
    }
    payroll_worker_base {
        integer worker_id FK
        integer changed_by FK
    }
    roles {
        integer id PK
    }
    rota_shifts {
        integer id PK
        integer user_id FK
        integer created_by FK
    }
    sorting_teams {
        integer id PK
    }
```

### 3.9 Kommunikáció

```mermaid
erDiagram
    chat_rooms ||--o{ chat_room_members : "room_id"
    chat_rooms ||--o{ chat_messages : "room_id"
    chat_messages {
        integer id PK
        integer room_id FK
        integer sender_id FK
    }
    chat_room_members {
        integer room_id FK
        integer user_id FK
    }
    chat_rooms {
        integer id PK
        integer created_by FK
    }
    emails {
        integer id PK
        integer owner_user_id FK
    }
    notifications {
        integer id PK
        integer user_id FK
    }
    user_todos {
        integer id PK
        integer user_id FK
    }
```

## 4. Normalizálás

### 4.1 Első normálforma (1NF)

Minden oszlop atomi értéket tárol, nincs ismétlődő oszlopcsoport. A többértékű adatok külön
táblába kerültek: a rendelés tételei (`order_items`), a számla tételei (`invoice_items`), a
csapat tagjai (`sorting_team_members`, `sorting_team_helpers`), a beszélgetés tagjai
(`chat_room_members`), az okos mappa feltételei (`smart_folder_rules`).

### 4.2 Második normálforma (2NF)

Minden táblának egyoszlopos helyettesítő kulcsa van (`id`), így részleges függés nem lehet. Ahol
a természetes kulcs összetett, azt egyedi megszorítás védi – például `order_items (order_id, package_id)`
vagy `collection_stops (run_id, container_id)` –, a nem kulcs oszlopok pedig az egész kulcstól függenek.

### 4.3 Harmadik normálforma (3NF)

Nem kulcs oszlop nem függ másik nem kulcs oszloptól. A csomag összetételét (célcsoport, ruhatípus,
minőség, csomagtípus) idegen kulcsok adják a kódtörzsekre, nem szöveges másolatok; a szerepkör,
a raktárhely, a pénznem és az ÁFA-típus szintén saját táblában van.

### 4.4 Tudatos eltérések

| Hely | Eltérés | Indoklás |
| --- | --- | --- |
| `inventory_packages.qr_code` | A kód a kódtörzsek kódjait is tartalmazza | A címkén olvasható, nyomtatott azonosító; létrehozás után nem változik |
| `invoices.partner_*` | A partner neve, adószáma, címe a számlán is | A kiállított számla jogilag nem változhat, ha a partner adatai később módosulnak |
| `invoices` összegei | Nettó, ÁFA, bruttó tárolva | A kiállított számla összegei rögzítettek, nem számolhatók újra más kerekítéssel |
| `orders.total_weight_kg`, `total_price` | A tételekből számolható összeg | Gyors listázás; a szolgáltatásréteg minden tételmódosításkor újraszámolja |
| `change_log` | A módosított sor adatai másolatként | Napló: a változás pillanatát rögzíti |

## 5. Integritás

- **Idegen kulcsok:** 133 kapcsolat; törléskor `SET NULL` vagy tiltás, ahol a hivatkozott adat
  nem tűnhet el (pl. kiállított számla).
- **`CHECK`-feltételek:** állapotértékek, nem negatív mennyiségek, pontos decimális formátum.
- **Részleges egyedi indexek:** egyszerre csak egy aktív rekord lehet ugyanarra (pl. egy sofőrnek
  egy nyitott köre egy napon).
- **Tranzakciók:** minden üzleti művelet egy tranzakció; hibánál visszagörgetés.

## 6. Indexek

| Index | Tábla | Oszlopok | Egyedi | Feltétel |
| --- | --- | --- | --- | --- |
| `idx_bank_transactions_account_date` | `bank_transactions` | `account_id, booking_date, id` |  |  |
| `idx_invoice_events_invoice` | `invoice_events` | `invoice_id` |  |  |
| `idx_rota_shifts_day` | `rota_shifts` | `work_day` |  |  |
| `idx_stocktake_counts_session` | `stocktake_counts` | `session_id` |  |  |
| `idx_packages_qr_code_nocase` | `inventory_packages` | `qr_code COLLATE NOCASE` |  |  |
| `idx_packages_status` | `inventory_packages` | `status` |  |  |
| `idx_packages_location` | `inventory_packages` | `location_id` |  |  |
| `idx_packages_created_at` | `inventory_packages` | `created_at` |  |  |
| `idx_packages_order_allocation` | `inventory_packages` | `target_group_id, garment_type_id, quality_grade_id, package_type_id, created_at, id, location_id` |  | `WHERE status = 'IN_STOCK'` |
| `idx_movements_package` | `stock_movements` | `package_id` |  |  |
| `idx_invoices_direction` | `invoices` | `direction` |  |  |
| `idx_invoices_status` | `invoices` | `status` |  |  |
| `idx_invoices_order` | `invoices` | `order_id` |  |  |
| `idx_collection_containers_driver` | `collection_containers` | `driver_id` |  |  |
| `idx_collection_runs_driver` | `collection_runs` | `driver_id, run_day` |  |  |
| `idx_collection_stops_run` | `collection_stops` | `run_id, stop_order` |  |  |
| `idx_collection_run_payments_stop` | `collection_run_payments` | `stop_id` |  |  |
| `idx_vat_checks_number` | `vat_checks` | `vat_number, checked_at` |  |  |
| `idx_invoices_single_credit_note` | `invoices` | `credit_for_invoice_id` | igen | `WHERE category = 'CREDIT_NOTE' AND credit_for_invoice_id IS NOT NULL` |
| `idx_invoices_single_open_order` | `invoices` | `order_id` | igen | `WHERE order_id IS NOT NULL AND direction = 'OUTGOING' AND category <> 'CREDIT_NOTE' AND status IN ('DRAFT', 'ISSUED', 'OVERDUE')` |
| `idx_invoices_customer` | `invoices` | `customer_id` |  |  |
| `idx_invoice_items_invoice` | `invoice_items` | `invoice_id` |  |  |
| `idx_movements_created_at` | `stock_movements` | `created_at` |  |  |
| `idx_orders_customer` | `orders` | `customer_id` |  |  |
| `idx_orders_status` | `orders` | `status` |  |  |
| `idx_order_items_order` | `order_items` | `order_id` |  |  |
| `idx_order_items_package` | `order_items` | `package_id` |  |  |
| `idx_emails_owner_folder` | `emails` | `owner_user_id, folder` |  |  |
| `idx_chat_messages_room` | `chat_messages` | `room_id, created_at` |  |  |
| `idx_chat_members_user` | `chat_room_members` | `user_id` |  |  |
| `idx_notifications_user_read` | `notifications` | `user_id, is_read, created_at` |  |  |
| `idx_user_todos_user` | `user_todos` | `user_id, completed` |  |  |
| `idx_sorting_bag_inventory` | `sorting_bags` | `inventory_package_id` | igen |  |
| `idx_sorting_requests_sorter_day` | `sorting_requests` | `sorter_id, work_day` |  |  |
| `idx_sorting_bags_request` | `sorting_bags` | `request_id` |  |  |
| `idx_nav_reports_invoice` | `nav_invoice_reports` | `invoice_id` |  |  |
| `idx_nav_reports_state` | `nav_invoice_reports` | `state, next_attempt_at` |  |  |
| `idx_nav_reports_single_live` | `nav_invoice_reports` | `invoice_id, operation` | igen | `WHERE state NOT IN ('ERROR', 'ABORTED')` |
| `idx_nav_report_events_report` | `nav_report_events` | `report_id, id` |  |  |
| `idx_purchase_lots_supplier` | `purchase_lots` | `supplier_id` |  |  |
| `idx_purchase_lots_received` | `purchase_lots` | `received_on` |  |  |
| `idx_purchase_lot_events_lot` | `purchase_lot_events` | `lot_id, id` |  |  |
| `idx_yield_baseline_active` | `grade_yield_baselines` | `active, period_to` |  |  |
| `idx_yield_baseline_single_active` | `grade_yield_baselines` | `active` | igen | `WHERE active = 1` |
| `idx_yield_baseline_shares_unique` | `grade_yield_baseline_shares` | `baseline_id, IFNULL(quality_grade_id, 0` | igen |  |
| `idx_downtime_day` | `downtime_events` | `work_day` |  |  |
| `idx_downtime_reason` | `downtime_events` | `reason_id` |  |  |
| `idx_handover_day` | `shift_handovers` | `work_day, shift_code` |  |  |
| `idx_handover_issue_open` | `shift_handover_issues` | `state, created_at` |  |  |
| `idx_change_log_row` | `change_log` | `table_name, row_id` |  |  |
| `idx_sync_conflicts_open` | `sync_conflicts` | `state, table_name, row_id` |  |  |
| `idx_sync_conflicts_source_sequence` | `sync_conflicts` | `source_device_id, their_sequence` | igen |  |

## 7. Sémaverzió és migrációk

A `schema_versions` tábla rögzíti a séma verzióját. Régebbi adatbázis megnyitásakor a program
sorban lefuttatja a szükséges frissítéseket, mindegyiket tranzakcióban:

- `AssignmentConstraintsMigration`
- `ExactDecimalMigration`
- `NavReportForeignKeyMigration`
- `QuarantineMigration`
- `SchemaConstraintsMigration`
- `SortingRawMaterialMigration`
- `SortingRosterMigration`
- `TimestampMigration`
- `WholeKilogramMigration`

## 8. Táblakatalógus

### 8.1 Rendszer és jogosultság

#### `app_settings`

Kulcs–érték beállítások (cégprofil, ÁFA-kezelés, funkciókapcsolók).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `setting_key` | TEXT | igen | PK |  |
| `setting_value` | TEXT | igen |  |  |

#### `roles`

Szerepkörök (SUPER_ADMIN … SORTING_HELPER).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name` | TEXT | igen |  |  |

#### `users`

Felhasználói fiókok BCrypt jelszóhash-sel, szerepkörrel és kijelölt állomással.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `username` | TEXT | igen | UK |  |
| `password_hash` | TEXT | igen |  |  |
| `full_name` | TEXT | igen |  |  |
| `last_name` | TEXT |  |  |  |
| `first_name` | TEXT |  |  |  |
| `email` | TEXT |  |  |  |
| `phone` | TEXT |  |  |  |
| `avatar_png` | BLOB |  |  |  |
| `role_id` | INTEGER | igen |  | → `roles.id` |
| `assigned_station_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `active` | INTEGER | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `role_module_permissions`

Szerepkör × menümodul hozzáférési mátrix.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `role_id` | INTEGER | igen |  | → `roles.id` |
| `module_code` | TEXT | igen |  |  |
| `enabled` | INTEGER | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `schema_versions`

Az adatbázisséma verziója és a lefutott frissítések.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `version` | INTEGER | igen | PK |  |
| `note` | TEXT | igen |  |  |
| `applied_at` | TEXT |  |  |  |
| `recorded_at` | TEXT | igen |  |  |

#### `devices`

Az adatbázist használó telepítések (eszközök) nyilvántartása.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen | UK |  |
| `kind` | TEXT | igen |  |  |
| `registered_at` | TEXT | igen |  |  |
| `last_seen_at` | TEXT |  |  |  |

`CHECK`-feltételek: 1 db.

#### `change_log`

A raktári adatok minden változásának naplója eszköz és felhasználó szerint.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `table_name` | TEXT | igen |  |  |
| `row_id` | INTEGER | igen |  |  |
| `operation` | TEXT | igen |  |  |
| `device_id` | INTEGER |  |  | → `devices.id` |
| `user_id` | INTEGER |  |  | → `users.id` |

`CHECK`-feltételek: 1 db.

#### `device_sync_state`

Eszközönként a legutóbb átvett változás sorszáma.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `device_id` | INTEGER | igen | PK | → `devices.id` |
| `sent_through` | INTEGER | igen |  |  |
| `received_through` | INTEGER | igen |  |  |
| `last_synced_at` | TEXT |  |  |  |

#### `sync_conflicts`

Két eszköz egymásnak ellentmondó módosításai feloldásra várva.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `table_name` | TEXT | igen |  |  |
| `row_id` | INTEGER | igen |  |  |
| `state` | TEXT | igen |  |  |
| `our_sequence` | INTEGER | igen |  |  |
| `our_device_id` | INTEGER |  |  | → `devices.id` |
| `our_user_id` | INTEGER |  |  | → `users.id` |
| `their_device` | TEXT |  |  |  |
| `their_user` | TEXT |  |  |  |
| `their_sequence` | INTEGER | igen |  |  |
| `source_device_id` | INTEGER |  |  | → `devices.id` |
| `noticed_at` | TEXT | igen |  |  |
| `resolved_at` | TEXT |  |  |  |
| `resolved_by` | INTEGER |  |  | → `users.id` |
| `resolution` | TEXT |  |  |  |

`CHECK`-feltételek: 2 db.

### 8.2 Kódtörzsek és raktárhelyek

#### `target_groups`

Célcsoportok (pl. női, férfi, gyerek) kóddal és alapárral.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `garment_types`

Ruhatípusok (pl. TSH – póló) kóddal és kg-alapárakkal.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `price_eur_per_kg` | TEXT | igen |  |  |
| `price_huf_per_kg` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `quality_grades`

Minőségi osztályok (A, B, C …).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `default_price_per_kg` | TEXT | igen |  |  |
| `default_price_huf_per_kg` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `package_types`

Csomagtípusok (bála, zsák, doboz, raklap) szokásos tömeggel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `tare_weight_kg` | TEXT | igen |  |  |
| `max_weight_kg` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |
| `common_weights_kg` | TEXT | igen |  |  |

`CHECK`-feltételek: 4 db.

#### `warehouse_locations`

Raktárhelyek: állomás, tárolóhely vagy kiadózóna, kapacitással.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `zone` | TEXT | igen |  |  |
| `aisle` | TEXT | igen |  |  |
| `shelf` | TEXT | igen |  |  |
| `location_type` | TEXT | igen |  |  |
| `max_capacity_kg` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `currencies`

Pénznemek, alapértelmezett IBAN-nal.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `symbol` | TEXT | igen |  |  |
| `decimal_places` | INTEGER | igen |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `tax_types`

ÁFA-típusok (HU 27%, EU B2B 0%, export 0% …) NAV-kóddal.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `rate_percent` | REAL | igen |  |  |
| `country_scope` | TEXT | igen |  |  |
| `nav_vat_exemption_case` | TEXT |  |  |  |
| `nav_vat_exemption_reason` | TEXT |  |  |  |
| `active` | INTEGER | igen |  |  |

`CHECK`-feltételek: 3 db.

### 8.3 Készlet és mozgások

#### `inventory_packages`

Egy fizikai csomag: QR-kód, összetétel, tömeg, hely, állapot.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `qr_code` | TEXT | igen | UK |  |
| `target_group_id` | INTEGER | igen |  | → `target_groups.id` |
| `garment_type_id` | INTEGER | igen |  | → `garment_types.id` |
| `quality_grade_id` | INTEGER | igen |  | → `quality_grades.id` |
| `package_type_id` | INTEGER | igen |  | → `package_types.id` |
| `location_id` | INTEGER | igen |  | → `warehouse_locations.id` |
| `weight_kg` | TEXT | igen |  |  |
| `hex_suffix` | TEXT | igen |  |  |
| `status` | TEXT | igen |  |  |
| `notes` | TEXT |  |  |  |
| `created_by` | INTEGER | igen |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `stock_movements`

Csomagmozgások naplója (felvétel, áthelyezés, foglalás, kiszállítás …).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `package_id` | INTEGER | igen |  | → `inventory_packages.id` |
| `movement_type` | TEXT | igen |  |  |
| `from_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `to_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `user_id` | INTEGER | igen |  | → `users.id` |
| `note` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `stocktake_sessions`

Leltárívek raktárhelyenként.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `scope_zone` | TEXT |  |  |  |
| `scope_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `status` | TEXT | igen |  |  |
| `note` | TEXT |  |  |  |
| `started_by` | INTEGER | igen |  | → `users.id` |
| `started_at` | TEXT | igen |  |  |
| `closed_by` | INTEGER |  |  | → `users.id` |
| `closed_at` | TEXT |  |  |  |

`CHECK`-feltételek: 1 db.

#### `stocktake_counts`

Leltár közben beolvasott csomagok és eltérések.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `session_id` | INTEGER | igen |  | → `stocktake_sessions.id` |
| `package_id` | INTEGER | igen |  | → `inventory_packages.id` |
| `outcome` | TEXT | igen |  |  |
| `expected_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `found_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `expected_grams` | INTEGER | igen |  |  |
| `counted_grams` | INTEGER |  |  |  |
| `note` | TEXT |  |  |  |
| `counted_by` | INTEGER | igen |  | → `users.id` |
| `counted_at` | TEXT | igen |  |  |

Összetett egyediség: `(session_id, package_id)`. `CHECK`-feltételek: 1 db.

#### `putaway_exchange`

Állomások közötti betárolási átadások (fájlos csere).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `site_id` | TEXT | igen |  |  |
| `station_id` | TEXT | igen |  |  |
| `operation_id` | TEXT | igen |  |  |
| `package_qr` | TEXT | igen |  |  |
| `from_location` | TEXT | igen |  |  |
| `to_location` | TEXT | igen |  |  |
| `actor_username` | TEXT | igen |  |  |
| `prior_movements` | INTEGER | igen |  |  |
| `occurred_at` | TEXT | igen |  |  |
| `outcome` | TEXT | igen |  |  |
| `observed_location` | TEXT |  |  |  |
| `observed_status` | TEXT |  |  |  |
| `received_by` | INTEGER |  |  | → `users.id` |
| `received_at` | TEXT |  |  |  |

Összetett egyediség: `(site_id, station_id, operation_id)`. `CHECK`-feltételek: 3 db.

#### `putaway_peer`

Ismert partnerállomások aláíró kulcsai.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `site_id` | TEXT | igen |  |  |
| `station_id` | TEXT | igen |  |  |
| `public_key` | TEXT | igen |  |  |
| `received_cursor` | INTEGER | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `putaway_resolution`

Betárolási átadások elfogadása vagy elutasítása.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `receipt_id` | INTEGER | igen | PK | → `putaway_exchange.id` |
| `decision` | TEXT | igen |  |  |
| `reason` | TEXT | igen |  |  |
| `resolved_by` | INTEGER | igen |  | → `users.id` |
| `reviewer_username` | TEXT | igen |  |  |
| `resolved_at` | TEXT | igen |  |  |
| `prior_location` | TEXT |  |  |  |
| `prior_status` | TEXT |  |  |  |
| `resulting_location` | TEXT |  |  |  |

`CHECK`-feltételek: 2 db.

### 8.4 Partnerek, rendelések

#### `customers`

Vevők és szállítók (CUSTOMER / SUPPLIER / BOTH) országkóddal, adószámmal.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen |  |  |
| `partner_type` | TEXT | igen |  |  |
| `contact_name` | TEXT |  |  |  |
| `email` | TEXT |  |  |  |
| `phone` | TEXT |  |  |  |
| `address` | TEXT |  |  |  |
| `tax_number` | TEXT |  |  |  |
| `country_code` | TEXT | igen |  |  |
| `preferred_currency` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `vat_checks`

EU közösségi adószám-ellenőrzések (VIES) eredménye és dátuma.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `customer_id` | INTEGER |  |  | → `customers.id` |
| `vat_number` | TEXT | igen |  |  |
| `valid` | INTEGER | igen |  |  |
| `consultation_number` | TEXT |  |  |  |
| `registered_name` | TEXT |  |  |  |
| `registered_address` | TEXT |  |  |  |

`CHECK`-feltételek: 3 db.

#### `orders`

Vevői rendelés: állapot, pénznem, kiadókapu, sofőr, szállítási nap.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `order_number` | TEXT | igen | UK |  |
| `customer_id` | INTEGER | igen |  | → `customers.id` |
| `status` | TEXT | igen |  |  |
| `currency` | TEXT | igen |  |  |
| `total_weight_kg` | TEXT | igen |  |  |
| `total_price` | TEXT | igen |  |  |
| `notes` | TEXT |  |  |  |
| `created_by` | INTEGER | igen |  | → `users.id` |
| `assigned_forklift_id` | INTEGER |  |  | → `users.id` |
| `dispatch_location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `customer_arrived_at` | TEXT |  |  |  |
| `delivery_date` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |
| `shipped_at` | TEXT |  |  |  |

`CHECK`-feltételek: 3 db.

#### `order_items`

Rendeléshez foglalt csomagok egyedi kg-árral.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `order_id` | INTEGER | igen |  | → `orders.id` |
| `package_id` | INTEGER | igen |  | → `inventory_packages.id` |
| `price_per_kg` | TEXT | igen |  |  |
| `line_total` | TEXT | igen |  |  |
| `handover_scanned` | INTEGER | igen |  |  |

Összetett egyediség: `(order_id, package_id)`. `CHECK`-feltételek: 3 db.

#### `order_requested_products`

Ütemezett rendelés kért termékei mennyiséggel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `order_id` | INTEGER | igen |  | → `orders.id` |
| `target_group_id` | INTEGER | igen |  | → `target_groups.id` |
| `garment_type_id` | INTEGER | igen |  | → `garment_types.id` |
| `quality_grade_id` | INTEGER | igen |  | → `quality_grades.id` |
| `package_type_id` | INTEGER | igen |  | → `package_types.id` |
| `quantity` | INTEGER | igen |  |  |

Összetett egyediség: `(order_id, target_group_id, garment_type_id, quality_grade_id, package_type_id)`. `CHECK`-feltételek: 1 db.

#### `order_webshop_references`

Webshopból importált rendelés külső azonosítója.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `order_id` | INTEGER | igen | PK | → `orders.id` |
| `source` | TEXT | igen |  |  |
| `external_id` | TEXT | igen |  |  |

Összetett egyediség: `(source, external_id)`.

### 8.5 Számlázás, pénzügy, NAV

#### `invoices`

Kimenő és bejövő számlák, jóváírások, előleg- és díjbekérők adatai.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `invoice_number` | TEXT | igen | UK |  |
| `direction` | TEXT | igen |  |  |
| `category` | TEXT | igen |  |  |
| `order_id` | INTEGER |  |  | → `orders.id` |
| `customer_id` | INTEGER |  |  | → `customers.id` |
| `partner_name` | TEXT | igen |  |  |
| `partner_tax_number` | TEXT |  |  |  |
| `partner_address` | TEXT |  |  |  |
| `partner_email` | TEXT |  |  |  |
| `status` | TEXT | igen |  |  |
| `issue_date` | TEXT | igen |  |  |
| `due_date` | TEXT | igen |  |  |
| `paid_date` | TEXT |  |  |  |
| `net_amount` | TEXT | igen |  |  |
| `vat_rate` | REAL | igen |  |  |
| `tax_type_code` | TEXT |  |  |  |
| `vat_amount` | TEXT | igen |  |  |
| `gross_amount` | TEXT | igen |  |  |
| `currency` | TEXT | igen |  |  |
| `exchange_rate` | TEXT | igen |  |  |
| `attachment_path` | TEXT |  |  |  |
| `archived_pdf_path` | TEXT |  |  |  |
| `credit_for_invoice_id` | INTEGER |  |  | → `invoices.id` |
| `created_by` | INTEGER | igen |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 7 db.

#### `invoice_items`

Számlatételek; az előlegszámla levonása is tételként.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `invoice_id` | INTEGER | igen |  | → `invoices.id` |
| `description` | TEXT | igen |  |  |
| `quantity` | TEXT | igen |  |  |
| `unit` | TEXT | igen |  |  |
| `unit_price` | TEXT | igen |  |  |
| `line_net` | TEXT | igen |  |  |
| `advance_invoice_id` | INTEGER |  |  | → `invoices.id` |

`CHECK`-feltételek: 3 db.

#### `invoice_events`

Számlák állapotváltozásainak auditnaplója.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `invoice_id` | INTEGER | igen |  | → `invoices.id` |
| `event_type` | TEXT | igen |  |  |
| `from_status` | TEXT |  |  |  |
| `to_status` | TEXT |  |  |  |
| `note` | TEXT |  |  |  |
| `user_id` | INTEGER |  |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `bank_accounts`

Bankszámlák pénznemenként (demó és kézi).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `bank_name` | TEXT | igen |  |  |
| `account_name` | TEXT | igen |  |  |
| `account_reference` | TEXT | igen |  |  |
| `bic` | TEXT | igen |  |  |
| `currency` | TEXT | igen |  | → `currencies.code` |
| `opening_date` | TEXT | igen |  |  |
| `opening_balance` | TEXT | igen |  |  |
| `demo` | INTEGER | igen |  |  |

Összetett egyediség: `(bank_name, account_reference, currency)`. `CHECK`-feltételek: 2 db.

#### `bank_transactions`

Jóváírások és terhelések pontos decimális összeggel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `account_id` | INTEGER | igen |  | → `bank_accounts.id` |
| `booking_date` | TEXT | igen |  |  |
| `amount` | TEXT | igen |  |  |
| `counterparty` | TEXT | igen |  |  |
| `reference` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `smart_folders`

Mentett számla- és levélkeresések (okos mappák).

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `owner_user_id` | INTEGER | igen |  | → `users.id` |
| `scope` | TEXT | igen |  |  |
| `name` | TEXT | igen |  |  |
| `icon` | TEXT | igen |  |  |

Összetett egyediség: `(owner_user_id, scope, name COLLATE NOCASE)`. `CHECK`-feltételek: 2 db.

#### `smart_folder_rules`

Az okos mappák feltételei.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `folder_id` | INTEGER | igen |  | → `smart_folders.id` |
| `field` | TEXT | igen |  |  |
| `value` | TEXT | igen |  |  |

#### `nav_invoice_reports`

Számlánkénti NAV Online Számla adatszolgáltatás állapota.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `invoice_id` | INTEGER | igen |  | → `invoices.id` |
| `operation` | TEXT | igen |  |  |
| `state` | TEXT | igen |  |  |
| `request_id` | TEXT |  |  |  |
| `transaction_id` | TEXT |  |  |  |
| `invoice_index` | INTEGER | igen |  |  |
| `response_code` | TEXT |  |  |  |
| `message` | TEXT |  |  |  |
| `attempt_count` | INTEGER | igen |  |  |
| `next_attempt_at` | TEXT |  |  |  |
| `submitted_at` | TEXT |  |  |  |
| `completed_at` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `nav_report_events`

A NAV-adatszolgáltatás egyes kísérletei és válaszai.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `report_id` | INTEGER | igen |  | → `nav_invoice_reports.id` |
| `from_state` | TEXT |  |  |  |
| `to_state` | TEXT | igen |  |  |
| `detail` | TEXT |  |  |  |
| `created_by` | INTEGER |  |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

### 8.6 Alapanyag és válogatás

#### `purchase_lots`

Beérkezett alapanyagtétel: szállító, származás, vámtarifaszám, jogi minősítés.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `reference` | TEXT | igen | UK |  |
| `supplier_id` | INTEGER |  |  | → `customers.id` |
| `origin_country` | TEXT | igen |  |  |
| `collection_channel` | TEXT | igen |  |  |
| `customs_code` | TEXT |  |  |  |
| `customs_description` | TEXT |  |  |  |
| `purchase_price_per_kg` | TEXT | igen |  |  |
| `currency` | TEXT | igen |  |  |
| `gross_weight_kg` | TEXT | igen |  |  |
| `net_weight_kg` | TEXT | igen |  |  |
| `legal_status` | TEXT | igen |  |  |
| `assessed_by` | INTEGER |  |  | → `users.id` |
| `assessed_at` | TEXT |  |  |  |
| `assessment_basis` | TEXT |  |  |  |
| `assessment_place` | TEXT |  |  |  |
| `invoice_id` | INTEGER |  |  | → `invoices.id` |
| `notes` | TEXT |  |  |  |
| `received_by` | INTEGER | igen |  | → `users.id` |
| `received_on` | TEXT | igen |  |  |
| `created_at` | TEXT | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 5 db.

#### `purchase_lot_events`

Az alapanyagtétel minősítésének és változásainak naplója.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `lot_id` | INTEGER | igen |  | → `purchase_lots.id` |
| `event_type` | TEXT | igen |  |  |
| `detail` | TEXT |  |  |  |
| `created_by` | INTEGER |  |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `sorting_raw_lots`

Válogatásra kiadható nyersanyag-adagok.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `reference` | TEXT | igen | UK |  |
| `material` | TEXT | igen |  |  |
| `source_area` | TEXT | igen |  |  |
| `location_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `purchase_lot_id` | INTEGER |  |  | → `purchase_lots.id` |
| `received_grams` | INTEGER | igen |  |  |
| `available_grams` | INTEGER | igen |  |  |
| `received_by` | INTEGER | igen |  | → `users.id` |
| `received_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `sorting_teams`

Válogatócsapatok állomással és vezetővel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen | UK |  |
| `driver_id` | INTEGER | igen |  | → `users.id` |
| `station_id` | INTEGER | igen |  | → `warehouse_locations.id` |
| `target_grams` | INTEGER | igen |  |  |
| `bonus_basis_points` | INTEGER |  |  |  |

`CHECK`-feltételek: 2 db.

#### `sorting_team_members`

A csapatok válogatói.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `sorter_id` | INTEGER | igen | PK | → `users.id` |
| `team_id` | INTEGER | igen |  | → `sorting_teams.id` |

#### `sorting_team_helpers`

A csapatok segédei.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `team_id` | INTEGER | igen |  | → `sorting_teams.id` |
| `helper_id` | INTEGER | igen |  | → `users.id` |

#### `sorting_requests`

Válogatói anyagigénylés, kiszállítás és feldolgozott mennyiség.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `sorter_id` | INTEGER | igen |  | → `users.id` |
| `team_id` | INTEGER | igen |  | → `sorting_teams.id` |
| `driver_id` | INTEGER | igen |  | → `users.id` |
| `station_id` | INTEGER | igen |  | → `warehouse_locations.id` |
| `target_grams` | INTEGER | igen |  |  |
| `bonus_basis_points` | INTEGER |  |  |  |
| `requested_grams` | INTEGER |  |  |  |
| `requested_at` | TEXT | igen |  |  |
| `requested_lot_id` | INTEGER |  |  | → `sorting_raw_lots.id` |
| `lot_id` | INTEGER |  |  | → `sorting_raw_lots.id` |
| `delivered_grams` | INTEGER |  |  |  |
| `delivered_at` | TEXT |  |  |  |
| `processed_grams` | INTEGER |  |  |  |
| `finished_at` | TEXT |  |  |  |
| `work_day` | TEXT |  |  |  |
| `cancelled_at` | TEXT |  |  |  |

`CHECK`-feltételek: 7 db.

#### `sorting_request_helpers`

Az igényléshez beosztott segédek.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `request_id` | INTEGER | igen |  | → `sorting_requests.id` |
| `helper_id` | INTEGER | igen |  | → `users.id` |

#### `sorting_bags`

Válogatott zsákok: osztályozás, csomagolás, címkézett csomag.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `request_id` | INTEGER | igen |  | → `sorting_requests.id` |
| `target_group_id` | INTEGER | igen |  | → `target_groups.id` |
| `garment_type_id` | INTEGER | igen |  | → `garment_types.id` |
| `quality_grade_id` | INTEGER | igen |  | → `quality_grades.id` |
| `weight_grams` | INTEGER | igen |  |  |
| `reported_at` | TEXT | igen |  |  |
| `package_type_id` | INTEGER |  |  | → `package_types.id` |
| `packed_at` | TEXT |  |  |  |
| `packed_by` | INTEGER |  |  | → `users.id` |
| `pack_day` | TEXT |  |  |  |
| `inventory_package_id` | INTEGER |  |  | → `inventory_packages.id` |
| `registered_by` | INTEGER |  |  | → `users.id` |
| `registered_at` | TEXT |  |  |  |

`CHECK`-feltételek: 2 db.

#### `grade_yield_baselines`

Várható minőségi megoszlás (kihozatal) alapértékei.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen |  |  |
| `period_from` | TEXT | igen |  |  |
| `period_to` | TEXT | igen |  |  |
| `processed_grams` | INTEGER | igen |  |  |
| `active` | INTEGER | igen |  |  |
| `captured_by` | INTEGER | igen |  | → `users.id` |
| `captured_at` | TEXT | igen |  |  |
| `notes` | TEXT |  |  |  |

`CHECK`-feltételek: 2 db.

#### `grade_yield_baseline_shares`

Az alapértékek minőségi osztályonkénti arányai.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `baseline_id` | INTEGER | igen |  | → `grade_yield_baselines.id` |
| `quality_grade_id` | INTEGER |  |  | → `quality_grades.id` |
| `share_basis_points` | INTEGER | igen |  |  |

Összetett egyediség: `(baseline_id, quality_grade_id)`. `CHECK`-feltételek: 1 db.

#### `downtime_reasons`

Állásidő-okok törzse.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `loss_group` | TEXT | igen |  |  |
| `name_en` | TEXT | igen |  |  |
| `name_hu` | TEXT | igen |  |  |
| `attributable` | INTEGER | igen |  |  |
| `active` | INTEGER | igen |  |  |
| `created_by` | INTEGER |  |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |
| `retired_at` | TEXT |  |  |  |

`CHECK`-feltételek: 4 db.

#### `downtime_events`

Rögzített állásidők csapatonként.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `work_day` | TEXT | igen |  |  |
| `team_id` | INTEGER |  |  | → `sorting_teams.id` |
| `sorter_id` | INTEGER |  |  | → `users.id` |
| `station_id` | INTEGER |  |  | → `warehouse_locations.id` |
| `started_at` | TEXT | igen |  |  |
| `ended_at` | TEXT |  |  |  |
| `minutes` | INTEGER |  |  |  |
| `people_affected` | INTEGER | igen |  |  |
| `reason_id` | INTEGER |  |  | → `downtime_reasons.id` |
| `note` | TEXT |  |  |  |
| `opened_by` | INTEGER | igen |  | → `users.id` |
| `opened_at` | TEXT | igen |  |  |
| `closed_by` | INTEGER |  |  | → `users.id` |
| `closed_at` | TEXT |  |  |  |

`CHECK`-feltételek: 3 db.

#### `shift_handovers`

Műszakátadási jegyzőkönyvek.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `work_day` | TEXT | igen |  |  |
| `shift_code` | TEXT | igen |  |  |
| `outgoing_by` | INTEGER | igen |  | → `users.id` |
| `equipment_status` | TEXT | igen |  |  |
| `staffing_notes` | TEXT | igen |  |  |
| `safety_items` | TEXT | igen |  |  |
| `must_know` | TEXT | igen |  |  |
| `processed_grams` | INTEGER | igen |  |  |
| `target_grams` | INTEGER | igen |  |  |
| `output_grams` | INTEGER | igen |  |  |
| `downtime_minutes` | INTEGER | igen |  |  |
| `primary_cause_reason_id` | INTEGER |  |  | → `downtime_reasons.id` |
| `submitted_at` | TEXT | igen |  |  |
| `acknowledged_by` | INTEGER |  |  | → `users.id` |
| `acknowledged_at` | TEXT |  |  |  |

Összetett egyediség: `(work_day, shift_code)`. `CHECK`-feltételek: 1 db.

#### `shift_handover_issues`

Az átadáskor nyitva maradt ügyek és felelőseik.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `handover_id` | INTEGER | igen |  | → `shift_handovers.id` |
| `summary` | TEXT | igen |  |  |
| `owner_id` | INTEGER | igen |  | → `users.id` |
| `due_on` | TEXT | igen |  |  |
| `state` | TEXT | igen |  |  |
| `created_at` | TEXT | igen |  |  |
| `escalated_at` | TEXT |  |  |  |
| `escalated_to` | INTEGER |  |  | → `users.id` |
| `resolved_at` | TEXT |  |  |  |
| `resolved_by` | INTEGER |  |  | → `users.id` |
| `resolution` | TEXT |  |  |  |

`CHECK`-feltételek: 2 db.

### 8.7 Begyűjtés

#### `collection_vans`

Begyűjtő furgonok rendszámmal és teherbírással.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `plate` | TEXT | igen | UK |  |
| `name` | TEXT | igen |  |  |
| `payload_kg` | TEXT | igen |  |  |
| `active` | INTEGER | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `collection_containers`

Utcai gyűjtőkonténerek címmel, koordinátával, felelős sofőrrel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `code` | TEXT | igen | UK |  |
| `address` | TEXT | igen |  |  |
| `latitude` | TEXT |  |  |  |
| `longitude` | TEXT |  |  |  |
| `driver_id` | INTEGER |  |  | → `users.id` |
| `active` | INTEGER | igen |  |  |
| `note` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `collection_runs`

Napi begyűjtőkör: sofőr, furgon, állapot, megtett km.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `run_day` | TEXT | igen |  |  |
| `driver_id` | INTEGER | igen |  | → `users.id` |
| `van_id` | INTEGER | igen |  | → `collection_vans.id` |
| `state` | TEXT | igen |  |  |
| `departed_at` | TEXT |  |  |  |
| `returned_at` | TEXT |  |  |  |
| `distance_km` | TEXT |  |  |  |
| `note` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |
| `updated_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

#### `collection_stops`

A kör megállói sorrendben, ürítési eredménnyel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `run_id` | INTEGER | igen |  | → `collection_runs.id` |
| `container_id` | INTEGER | igen |  | → `collection_containers.id` |
| `stop_order` | INTEGER | igen |  |  |
| `outcome` | TEXT |  |  |  |
| `bags` | INTEGER |  |  |  |
| `marked_at` | TEXT |  |  |  |
| `note` | TEXT |  |  |  |

Összetett egyediség: `(run_id, container_id)`. `CHECK`-feltételek: 2 db.

#### `collection_run_payments`

Megállónként kifizetett vagy beszedett összegek.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `stop_id` | INTEGER | igen |  | → `collection_stops.id` |
| `paid_amount` | TEXT | igen |  |  |
| `currency` | TEXT | igen |  |  |
| `paid_to` | TEXT | igen |  |  |
| `receipt_number` | TEXT |  |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

### 8.8 Bér és beosztás

#### `rota_shifts`

Műszakbeosztás dolgozónként és naponként.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `user_id` | INTEGER | igen |  | → `users.id` |
| `work_day` | TEXT | igen |  |  |
| `shift_code` | TEXT | igen |  |  |
| `start_minute` | INTEGER | igen |  |  |
| `end_minute` | INTEGER | igen |  |  |
| `note` | TEXT |  |  |  |
| `created_by` | INTEGER |  |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

Összetett egyediség: `(user_id, work_day)`. `CHECK`-feltételek: 3 db.

#### `payroll_departments`

Bérszámfejtési részlegek.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen | UK |  |
| `sorting_team_id` | INTEGER |  | UK | → `sorting_teams.id` |

#### `payroll_worker_base`

Dolgozónkénti havi bruttó alapbér, érvényességgel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `worker_id` | INTEGER | igen |  | → `users.id` |
| `effective_from` | TEXT | igen |  |  |
| `monthly_gross_huf` | INTEGER | igen |  |  |
| `changed_by` | INTEGER | igen |  | → `users.id` |

`CHECK`-feltételek: 1 db.

#### `payroll_department_rates`

Részleg- és szerepkörfüggő óradíjak.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `department_id` | INTEGER | igen |  | → `payroll_departments.id` |
| `role_code` | TEXT | igen |  | → `roles.code` |
| `effective_from` | TEXT | igen |  |  |
| `daily_gross_huf` | INTEGER | igen |  |  |
| `bonus_basis_points` | INTEGER | igen |  |  |
| `changed_by` | INTEGER | igen |  | → `users.id` |

`CHECK`-feltételek: 2 db.

#### `payroll_shifts`

Napi ledolgozott műszakok és pótlékok.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `worker_id` | INTEGER | igen |  | → `users.id` |
| `work_day` | TEXT | igen |  |  |
| `department_id` | INTEGER | igen |  | → `payroll_departments.id` |
| `role_code` | TEXT | igen |  | → `roles.code` |
| `shift_basis_points` | INTEGER | igen |  |  |
| `approved_bonus` | INTEGER | igen |  |  |
| `saved_by` | INTEGER | igen |  | → `users.id` |

Összetett egyediség: `(worker_id, work_day, department_id, role_code)`. `CHECK`-feltételek: 2 db.

### 8.9 Kommunikáció

#### `emails`

Belső és külső levelek mellékletekkel.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `owner_user_id` | INTEGER | igen |  | → `users.id` |
| `folder` | TEXT | igen |  |  |
| `from_address` | TEXT | igen |  |  |
| `to_addresses` | TEXT | igen |  |  |
| `cc_addresses` | TEXT |  |  |  |
| `subject` | TEXT | igen |  |  |
| `body` | TEXT | igen |  |  |
| `attachment_path` | TEXT |  |  |  |
| `is_read` | INTEGER | igen |  |  |
| `is_external` | INTEGER | igen |  |  |
| `delivery_status` | TEXT | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 3 db.

#### `chat_rooms`

Csoportos és közvetlen beszélgetések.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `name` | TEXT | igen |  |  |
| `room_type` | TEXT | igen |  |  |
| `topic` | TEXT |  |  |  |
| `created_by` | INTEGER | igen |  | → `users.id` |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `chat_room_members`

A beszélgetések tagjai.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `room_id` | INTEGER | igen |  | → `chat_rooms.id` |
| `user_id` | INTEGER | igen |  | → `users.id` |
| `last_read_at` | TEXT |  |  |  |

#### `chat_messages`

Üzenetek.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `room_id` | INTEGER | igen |  | → `chat_rooms.id` |
| `sender_id` | INTEGER | igen |  | → `users.id` |
| `body` | TEXT | igen |  |  |
| `created_at` | TEXT | igen |  |  |

#### `notifications`

Rendszerértesítések felhasználónként.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `user_id` | INTEGER | igen |  | → `users.id` |
| `category` | TEXT | igen |  |  |
| `title` | TEXT | igen |  |  |
| `message` | TEXT | igen |  |  |
| `target_view` | TEXT |  |  |  |
| `is_read` | INTEGER | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 1 db.

#### `user_todos`

Személyes teendők.

| Oszlop | Típus | Kötelező | Kulcs | Hivatkozás |
| --- | --- | --- | --- | --- |
| `id` | INTEGER | igen | PK |  |
| `user_id` | INTEGER | igen |  | → `users.id` |
| `title` | TEXT | igen |  |  |
| `priority` | TEXT | igen |  |  |
| `due_date` | TEXT |  |  |  |
| `completed` | INTEGER | igen |  |  |
| `created_at` | TEXT | igen |  |  |

`CHECK`-feltételek: 2 db.

# Programterv – ReWear WMS (`due-prog-03`)

> Készítette: Czudor Attila (WY4IND) · Dunaújvárosi Egyetem, Programozás III. · 2026-12-14

[Projektterv](Projektterv.md) · [Programterv](Programterv.md) · [Adatbázisterv](Adatbazisterv.md) · [Kódelemzés](Kodelemzes.md)

## 1. Áttekintés

A program rétegzett felépítésű asztali Java-alkalmazás: a Swing felület a szolgáltatásréteget
hívja, az az adatelérési réteget, az pedig a beágyazott SQLite adatbázist. A forráskód
279 fő Java forrásfájlból áll (60494 sor), amelyet 652 automatizált
egység- és integrációs teszt ellenőriz 103 tesztosztályban.

## 2. Architektúra

```mermaid
flowchart TB
    App[App – belépési pont] --> Login[LoginFrame]
    Login --> Main[MainFrame + modulnézetek]
    subgraph UI[ui – Swing felület]
        Main
    end
    subgraph SVC[service – üzleti logika]
        S1[InventoryService] & S2[OrderService] & S3[InvoiceService] & S4[SortingService] & S5[CollectionService]
    end
    subgraph DAO[dao – adatelérés]
        D1[InventoryPackageDao] & D2[OrderDao] & D3[InvoiceDao] & D4[CollectionDao]
    end
    Ctx[config.AppContext – összeállítás] -.létrehozza.-> SVC
    Ctx -.létrehozza.-> DAO
    UI --> SVC --> DAO --> DB[(SQLite: data/rewear-wms.db)]
    SVC --> NAV[nav – NAV Online Számla] --> NAVAPI((NAV API 3.0))
    SVC --> MNB((MNB árfolyam))
    SVC --> VIES((EU VIES))
    UI & SVC --> I18N[i18n – translations.csv]
```

Az `AppContext` az alkalmazás összeállítási pontja: induláskor egyszer létrehozza az adatbázis-kezelőt,
a DAO-kat és a szolgáltatásokat, és a nézetek innen kérik el őket. A graphify-elemzés szerint ez a
legtöbb kapcsolattal rendelkező osztály (lásd [Kódelemzés](Kodelemzes.md)).

### 2.1 Csomagok

| Csomag | Fájlok | Feladat |
| --- | ---: | --- |
| `App` | 1 | Belépési pont: téma, nyelv, adatbázis előkészítése, bejelentkezés indítása. |
| `config` | 31 | Összeállítás (`AppContext`), adatbázis-kapcsolat, séma, migrációk, demóadatok, beállítások, téma. |
| `ui` | 65 | Swing felület: főablak, nézetek modulonként, párbeszédablakok, közös stílus. |
| `service` | 59 | Üzleti logika, jogosultság-ellenőrzés, PDF- és CSV-export, integrációk. |
| `dao` | 34 | Adatelérés JDBC-vel, SQL-lekérdezések, sorok leképezése modellre. |
| `model` | 72 | Változtathatatlan adatosztályok (`record`) és felsorolások. |
| `nav` | 10 | NAV Online Számla 3.0 kliens: XML, aláírás, HTTP, válaszok. |
| `i18n` | 5 | Fordítások betöltése, nyelvváltás, felhasználónak szóló hibák. |
| `util` | 2 | Üzleti óra (éjszakai műszak napja), formázás. |

Részletezve: 34 DAO-osztály, 59 service-osztály és 72 modelltípus.

### 2.2 Csomagfüggőségek

A táblázat azt mutatja, hány fájl hivatkozik az adott csomagból a másikra (importok alapján):

| Csomag | Hivatkozott csomagok (fájlok száma) |
| --- | --- |
| `app` | `config` (1), `i18n` (1), `service` (1), `ui` (1), `util` (1) |
| `ui` | `i18n` (54), `config` (53), `model` (42), `service` (31), `util` (20), `dao` (10), `nav` (1) |
| `service` | `model` (45), `i18n` (43), `dao` (31), `util` (29), `config` (24), `ui` (11), `nav` (1) |
| `dao` | `config` (28), `model` (27), `util` (11), `i18n` (2) |
| `config` | `dao` (20), `model` (8), `util` (7), `service` (4), `i18n` (2), `nav` (1) |
| `model` | `i18n` (2), `dao` (1), `util` (1) |
| `nav` | `model` (4), `i18n` (1), `util` (1) |

A fő irány a tervezett `ui → service → dao → model`. Két ismert eltérés van:

- néhány nézet a DAO-réteg beágyazott adattípusait és kivételeit használja (pl.
  `InventoryPackageDao.AmbiguousQrCodeException`, `BankLedgerDao.Account`);
- a szolgáltatások értesítéseinek célnézete a `MainFrame.VIEW_*` állandókra hivatkozik, a PDF-exportálók
  pedig a céglogót a `ui.LogoAssets` osztályból veszik.

## 3. Modulok

| Modul | Nézet | Fő szolgáltatás | Feladat |
| --- | --- | --- | --- |
| Áttekintés | `DashboardView` | `TodoService`, `InventoryService` | Napi áttekintés: készlet, rendelések, pénzügyi és termelési mutatók, grafikonok. |
| Teendők | `TodoView` | `TodoService` | Szerepkörre szabott rendszerteendők és személyes teendők, egy kattintásos navigációval. |
| Válogatás | `SortingView` | `SortingService` | Válogatócsapatok, nyersanyag-igénylés, osztályozott zsákok, napi célok, állásidő. |
| Csomagfelvétel és QR | `PackageIntakeView` | `InventoryService` | Csomagfelvétel, QR-kód generálás, mentés előtti címkeelőnézet, nyomtatás. |
| Betárolás | `TransportView` | `InventoryService` | Címkézett csomagok mozgatása az állomásról a tárolóhelyre. |
| Összekészítés | `TransportView` | `OrderService`, `PickListService` | Rendelések összekészítése a kiadózónába szkenneléssel, útvonal szerinti szedőlista. |
| Begyűjtés | `CollectionView` | `CollectionService` | Begyűjtő furgonok, utcai konténerek, napi begyűjtőkörök, menetlevél. |
| QR Szkenner Állomás | `QrScannerView` | `ScannerService` | QR-szkenner állomás: kézi olvasó, képfájl dekódolása, gyorsműveletek. |
| Készlet | `InventoryView` | `InventoryService` | Készletlista szűréssel, tömeges áthelyezés és címkenyomtatás. |
| Raktárhelyek | `LocationsView` | `WarehouseLocationDao` | Raktárhelyek (állomás, tárolóhely, kiadózóna) kezelése. |
| Kódtörzsek | `DictionariesView` | `DictionaryDao` | Kódtörzsek: célcsoport, ruhatípus, minőség, csomagtípus, árak. |
| Ügyfelek | `CustomersView` | `PartnerStatementService` | Vevők és szállítók, folyószámla-kivonat, korosított kintlévőség, VIES-ellenőrzés. |
| Rendelések | `OrdersView` | `OrderService` | Rendelések, foglalás, árazás, pénznemváltás, kiadás és átadás. |
| Pénzügyek | `InvoicesView` | `InvoiceService` | Számlák, jóváírás, előleg, díjbekérő, bank, NAV, A60, pénzügyi riport. |
| Bérszámfejtés | `PayrollView` | `PayrollService` | Havi bérelőkészítés: alapbér, részlegek, óradíjak, műszakok, prémium. |
| Beosztás | `RotaView` | `RotaService` | Heti és havi műszakbeosztás. |
| Műszakátadás | `HandoverView` | `ShiftHandoverService` | Műszakátadási jegyzőkönyv nyitott ügyekkel. |
| Leltár | `StocktakeView` | `StocktakeService` | Leltár raktárhelyenként, eltérések és karantén. |
| Értesítések | `NotificationsView` | `NotificationService` | Automatikus üzemi értesítések és jelvények az oldalsávon. |
| Üzenetek | `MessagesView` | `ChatService` | Csoportos szobák és közvetlen üzenetek. |
| E-mail | `EmailView` | `EmailService` | Céges levelezőkliens mappákkal, mellékletekkel, okos mappákkal. |
| Admin és Karbantartás | `AdminView` | `RoleModuleService` | Felhasználók, jogosultságok, számlázási, NAV, bank, e-mail beállítások, mentés, napló. |

## 4. Használati esetek

```mermaid
flowchart LR
    OP([Állomásvezető]) --> UC1[UC-01 Csomag felvétele és címkézése]
    OP --> UC2[UC-02 QR-kód beolvasása]
    SD([Alapanyag-targoncás]) --> UC3[UC-03 Betárolás]
    MG([Raktárvezető]) --> UC4[UC-04 Rendelés felvétele és foglalás]
    DD([Kiszállítási targoncás]) --> UC5[UC-05 Összekészítés és rakodás]
    MG --> UC5
    AD([Adminisztrátor]) --> UC6[UC-06 Számla kiállítása és NAV-jelentés]
    SR([Válogató]) --> UC7[UC-07 Nyersanyag igénylése és zsák jelentése]
    CD([Begyűjtő sofőr]) --> UC8[UC-08 Begyűjtőkör]
    MG --> UC9[UC-09 Leltár]
    SA([Szuperadmin]) --> UC10[UC-10 Jogosultságok beállítása]
    AC([Könyvelő]) --> UC11[UC-11 Pénzügyek megtekintése]
```

| Azonosító | Szereplő | Előfeltétel | Fő lépések | Eredmény |
| --- | --- | --- | --- | --- |
| UC-01 | Állomásvezető | Bejelentkezett, állomáshoz rendelt | Célcsoport, típus, minőség, csomagtípus, tömeg megadása → előnézet → mentés → címke nyomtatása | Új `IN_STOCK` csomag egyedi QR-kóddal, `INTAKE` mozgás |
| UC-02 | Állomásvezető, raktárvezető | Csomag címkéje | Kód beolvasása kézi olvasóval vagy képből → csomag adatai → gyorsművelet (áthelyezés, leltár-ellenőrzés, újranyomtatás, rendelésbe tétel) | A művelet naplózva |
| UC-03 | Alapanyag-targoncás | Csomag az állomáson | Csomag beolvasása → cél tárolóhely kiválasztása → mozgatás | `RELOCATE` mozgás, értesítés |
| UC-04 | Raktárvezető | Vevő rögzítve | Rendelés létrehozása → termékek vagy csomagok hozzáadása → árazás | `DRAFT` rendelés, csomagok `RESERVED` |
| UC-05 | Kiszállítási targoncás, raktárvezető | `PACKING` rendelés | Csomagok szkennelése a kiadózónába → vevő megérkezett → rakodás ellenőrző szkenneléssel | `SHIPPED` rendelés, csomagok `SHIPPED` |
| UC-06 | Adminisztrátor, raktárvezető | Kiszállított rendelés | Számla előnézet → ÁFA-típus → kiállítás → PDF archiválás → NAV-jelentés | `ISSUED` számla, NAV-állapot `DONE` |
| UC-07 | Válogató, segéd | Csapat beosztva | Nyersanyag igénylése → kiszállítás → osztályozott zsákok jelentése → csomagolás → címkézés | Új készletcsomagok, napi teljesítmény |
| UC-08 | Begyűjtő sofőr, raktárvezető | Furgon és konténerek rögzítve | Kör tervezése → indulás → megállók eredménye → kifizetések → visszaérkezés km-rel | `RETURNED` kör, menetlevél PDF |
| UC-09 | Raktárvezető | Raktárhely kiválasztva | Leltárív nyitása → csomagok szkennelése → eltérések → lezárás | Hiányzó csomagok `QUARANTINED` |
| UC-10 | Szuperadmin | – | Szerepkör × modul mátrix módosítása | Azonnal érvényes hozzáférés |
| UC-11 | Könyvelő | – | Számlák, partnerek, bérelőkészítés megtekintése és exportja | Csak olvasás, módosítás nincs |

## 5. Osztálydiagramok

### 5.1 Raktári és kereskedelmi modell

```mermaid
classDiagram
    class InventoryPackage {
      long id
      String qrCode
      BigDecimal weightKg
      PackageStatus status
    }
    class WarehouseLocation {
      long id
      String code
      LocationType type
      BigDecimal maxCapacityKg
    }
    class Order {
      long id
      String orderNumber
      OrderStatus status
      String currency
      LocalDate deliveryDate
    }
    class OrderItem {
      long id
      BigDecimal pricePerKg
      BigDecimal lineTotal
      boolean handoverScanned
    }
    class Customer {
      long id
      String name
      PartnerType partnerType
      String taxNumber
      String countryCode
    }
    class Invoice {
      long id
      String invoiceNumber
      InvoiceDirection direction
      InvoiceStatus status
      BigDecimal grossAmount
    }
    class InvoiceItem {
      String description
      BigDecimal quantity
      BigDecimal unitPrice
    }
    class StockMovement {
      MovementType type
      LocalDateTime createdAt
    }
    class User {
      long id
      String username
      RoleCode role
    }
    InventoryPackage "*" --> "1" WarehouseLocation : helye
    InventoryPackage "1" <-- "*" StockMovement : mozgásai
    Order "1" *-- "*" OrderItem
    OrderItem "*" --> "1" InventoryPackage : foglalja
    Order "*" --> "1" Customer : vevő
    Invoice "*" --> "0..1" Order : rendelésből
    Invoice "1" *-- "*" InvoiceItem
    Invoice "*" --> "0..1" Customer : partner
    StockMovement "*" --> "1" User : végezte
```

### 5.2 Szolgáltatásréteg

```mermaid
classDiagram
    class AppContext {
      +getDatabaseManager()
      +getInventoryService()
      +getOrderService()
      +getInvoiceService()
      +getI18n()
    }
    class DatabaseManager {
      +executeInTransaction(fn)
      +runInTransaction(fn)
    }
    class InventoryService {
      +buildPreviewPackages()
      +commitPreviewedPackages()
      +relocatePackage()
      +discardPackage()
    }
    class OrderService {
      +createOrder()
      +addPackageToOrder()
      +allocateRequestedProducts()
      +scanOrderItemForHandover()
      +completeVerifiedHandover()
      +changeOrderStatus()
    }
    class InvoiceService {
      +reviewOrder()
      +saveReviewedOrder()
      +issueAdvanceInvoice()
      +issueCreditNote()
      +changeStatus()
    }
    class NavReportingService
    class InvoiceReportingHook {
      <<interface>>
    }
    AppContext --> DatabaseManager
    AppContext --> InventoryService
    AppContext --> OrderService
    AppContext --> InvoiceService
    InventoryService --> InventoryPackageDao
    InventoryService --> StockMovementDao
    OrderService --> OrderDao
    OrderService --> OrderItemDao
    InvoiceService --> InvoiceDao
    InvoiceService --> InvoiceReportingHook
    NavReportingService ..|> InvoiceReportingHook
    NavReportingService --> NavClient
```

## 6. Állapotgépek

### 6.1 Csomag (`PackageStatus`)

```mermaid
stateDiagram-v2
    [*] --> IN_STOCK : felvétel / címkézés
    IN_STOCK --> RESERVED : rendelésbe kerül
    RESERVED --> IN_STOCK : rendelésből kikerül / lemondás
    RESERVED --> SHIPPED : ellenőrzött rakodás
    IN_STOCK --> QUARANTINED : leltárhiány
    QUARANTINED --> IN_STOCK : előkerült
    IN_STOCK --> DISCARDED : selejtezés
    SHIPPED --> [*]
    DISCARDED --> [*]
```

### 6.2 Rendelés (`OrderStatus`)

```mermaid
stateDiagram-v2
    [*] --> DRAFT
    DRAFT --> PACKING : összekészítés indul
    PACKING --> DRAFT
    DRAFT --> SHIPPED : kiszállítás
    PACKING --> SHIPPED : ellenőrzött átadás
    DRAFT --> CANCELLED : lemondás (vezető)
    PACKING --> CANCELLED : lemondás (vezető)
    SHIPPED --> PACKING : visszanyitás (vezető)
    CANCELLED --> DRAFT : újranyitás (vezető)
```

Kiszállított rendelés közvetlenül nem mondható le: előbb vissza kell nyitni, ekkor a csomagok
újra foglaltak lesznek. Élő számlához vagy előleghez tartozó rendelés nem mondható le.

### 6.3 Számla (`InvoiceStatus`)

```mermaid
stateDiagram-v2
    [*] --> DRAFT
    [*] --> ISSUED
    DRAFT --> ISSUED : kiállítás
    ISSUED --> OVERDUE : fizetési határidő lejárt (automatikus)
    ISSUED --> PAID : fizetés
    OVERDUE --> PAID : fizetés
    PAID --> ISSUED : fizetés visszavonása (ha nincs jóváírás)
    ISSUED --> CANCELLED
```

Jóváíró számla és előlegszámla állapota kézzel nem változtatható. Számla nem törölhető: a
helyesbítés jóváíró számlával (`CN-ÉÉÉÉ-NNNN`) történik.

### 6.4 Begyűjtőkör (`RunState`)

```mermaid
stateDiagram-v2
    [*] --> PLANNED : tervezés
    PLANNED --> OUT : indulás
    PLANNED --> CANCELLED : lemondás
    OUT --> RETURNED : visszaérkezés (km)
    RETURNED --> RECEIVED : bevételezés
```

### 6.5 NAV-adatszolgáltatás (`NavReportState`)

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> SUBMITTED : manageInvoice
    SUBMITTED --> DONE : NAV elfogadta
    SUBMITTED --> WARN : elfogadva figyelmeztetéssel
    SUBMITTED --> ERROR : elutasítva
    ERROR --> PENDING : javítás után újraküldés
    PENDING --> ABORTED : megszakítva
    DONE --> ANNUL_REQUESTED : technikai érvénytelenítés
```

## 7. Szekvenciadiagramok

### 7.1 Csomagfelvétel (UC-01)

```mermaid
sequenceDiagram
    actor O as Állomásvezető
    participant V as PackageIntakeView
    participant P as ProductCodeService
    participant I as InventoryService
    participant D as InventoryPackageDao
    participant M as StockMovementDao
    participant N as NotificationService
    O->>V: adatok megadása
    V->>I: buildPreviewPackages(...)
    I->>P: QR-kód összeállítása
    P-->>I: ÉÉÉÉ-HH-NN-ÓÓ-PP-CÉL-TÍPUS-MIN-CSOM-KG-HEX
    I-->>V: előnézet
    O->>V: mentés
    V->>I: commitPreviewedPackages(...)
    activate I
    I->>D: insert (tranzakcióban)
    I->>M: INTAKE mozgás
    I->>N: értesítés a targoncásnak (betárolás)
    deactivate I
    V-->>O: címke előnézet és nyomtatás
```

### 7.2 Rendelés kiadása és számlázása (UC-05, UC-06)

```mermaid
sequenceDiagram
    actor R as Raktárvezető
    actor T as Kiszállítási targoncás
    participant OS as OrderService
    participant IS as InvoiceService
    participant H as NavReportingService
    participant NAV as NAV API
    R->>OS: assignForkliftAndDock()
    T->>OS: csomagok szkennelése a kiadózónába
    R->>OS: markCustomerArrived()
    loop minden csomag
        R->>OS: scanOrderItemForHandover(qr)
    end
    R->>OS: completeVerifiedHandover()
    OS-->>R: SHIPPED
    R->>IS: reviewOrder() → saveReviewedOrder(ÁFA-típus, MNB-árfolyam)
    IS->>H: számla kiállítva (InvoiceReportingHook)
    H->>NAV: tokenExchange, manageInvoice
    NAV-->>H: transactionId
    H->>NAV: queryTransactionStatus
    NAV-->>H: DONE / WARN / ERROR
```

### 7.3 Begyűjtőkör (UC-08)

```mermaid
sequenceDiagram
    actor M as Raktárvezető
    actor S as Begyűjtő sofőr
    participant C as CollectionService
    participant D as CollectionDao
    participant P as RunSheetPdfExporter
    M->>C: planRun(sofőr, furgon, nap)
    C->>D: kör és megállók mentése
    M->>P: menetlevél PDF
    S->>C: indulás (PLANNED → OUT)
    loop megállók
        S->>C: eredmény (EMPTIED / EMPTY / OVERFLOWING / DAMAGED), zsákok
        S->>C: kifizetés rögzítése
    end
    S->>C: visszaérkezés km-rel (OUT → RETURNED)
```

## 8. Fontos megoldások

### 8.1 QR-kód szerkezete

```text
ÉÉÉÉ-HH-NN-ÓÓ-PP-<CÉLCSOPORT>-<TÍPUS>-<MINŐSÉG>-<CSOMAGTÍPUS>-<TÖMEG>-<HEX2>
2026-11-12-11-23-L-TSH-A-A-25-3F
```

A kód ember által is olvasható: tartalmazza a felvétel idejét, a termék összetételét és a tömeget;
a végén álló két hexadecimális jegy biztosítja az egyediséget. Az értelmezést a `ProductCodeService`
végzi (`ParsedProductCode`).

### 8.2 Tranzakciók és egyidejűség

Minden írás a `DatabaseManager.executeInTransaction` / `runInTransaction` metódusán át, egy
tranzakcióban történik. Olvasás-utána-írás döntés előtt a program lefoglalja az SQLite írási zárát,
így két ablak nem foglalhatja le ugyanazt a csomagot.

### 8.3 Pénzösszegek és árfolyam

Az összegek `BigDecimal` típusúak, az adatbázisban pontos decimális szövegként, `CHECK`-feltétellel
tárolódnak. Devizás számlánál a program az MNB kiállítás napi (vagy azt megelőző utolsó) árfolyamát
rögzíti; ha a bank nem érhető el, a felhasználó kézzel adja meg vagy az utolsót használja.

### 8.4 Hibakezelés és többnyelvűség

A felhasználónak szóló hibák `UserFacingException`-ként, fordítási kulccsal keletkeznek, így a
felület a választott nyelven jeleníti meg őket. A nem várt hibákat az `UncaughtErrorHandler`
naplózza és jelzi. A fordítások a `translations.csv` fájlban vannak, nyelvenként egy oszlopban.

### 8.5 Biztonság

- Jelszavak BCrypt hash-sel; demójelszó és gyakori jelszó saját cégnél nem engedélyezett.
- 15 perc tétlenség után képernyőzár; a nyitott űrlapok megmaradnak.
- A NAV technikai felhasználó adatai és az e-mail jelszavak csak a futtató felhasználó által
  olvasható fájlban, az adatbázison kívül; mentésbe nem kerülnek.
- Mellékletek fájlaláírás alapján ellenőrizve, méretkorláttal.

### 8.6 Éjszakai műszak

A `BusinessClock` szerint 06:00 előtt a válogatás, csomagolás és állásidő az előző naphoz számít,
így az éjszakai műszak egy munkanapként jelenik meg.

## 9. Felhasználói felület

A képernyőképek a demó munkaterületen, magyar nyelven, adminisztrátori fiókkal készültek
(1400 × 900 képpont). A bal oldali sávban csak azok a modulok jelennek meg, amelyekhez a
bejelentkezett szerepkörnek joga van; a számok a jelvények (nyitott teendők, értesítések).

### 9.1 Első indítás

Új telepítéskor a program megkérdezi, hogy saját céggel vagy a demó munkaterülettel induljon.
Saját cégnél a rendszergazdai fiók adatai kötelezők, a szokásos törzsadatok és a kezdő polcrend
igény szerint bekerülhetnek.

![Első indítás: saját cég vagy demó munkaterület](img/01-telepites.png)

### 9.2 Bejelentkezés

Felhasználónév és jelszó; a nyelv a jobb felső sarokban váltható. A szerepkör szerinti gyors
belépés gombjai csak a demó munkaterületen látszanak.

![Bejelentkezés](img/02-bejelentkezes.png)

### 9.3 Raktári áttekintés

Napi mutatók (készlet, bevételezés, nyitott rendelések, állásidő, válogatás), készletsúly
minőség és terméktípus szerint, valamint a legutóbbi készletmozgások.

![Raktári áttekintés](img/03-attekintes.png)

### 9.4 Raktári készlet

Szűrhető csomaglista raktárhely, állapot, célcsoport, termék, minőség és csomagolás szerint;
innen indítható az áthelyezés, a címke-újranyomtatás és a CSV-export.

![Raktári készlet](img/04-keszlet.png)

### 9.5 Számlák és pénzügyek

Kimenő és bejövő számlák állapottal (kiállítva, fizetve), új számla, jóváírás és pénzügyi
áttekintés.

![Számlák és pénzügyi áttekintés](img/05-szamlak.png)

### 9.6 Válogatás

Alapanyag-bevételezés és -tételek, beszerzési tételek, válogatócsapatok, minőségi kihozatal,
állásidő és napi célok.

![Válogatás](img/06-valogatas.png)

## 10. Tesztelés

A tesztek JUnit 5-tel futnak (`./mvnw test`). Az adatbázist használó tesztek ideiglenes SQLite
fájllal dolgoznak, így a valódi adatokat nem érintik. A felületi tesztek a Swing komponenseket
fej nélküli (headless) módban vagy az eseményszálon ellenőrzik. A `DocumentationFiguresTest` a
dokumentumokban szereplő számadatokat veti össze a kóddal.

Csomagonként:

| Csomag | Osztályok | Tesztek |
| --- | ---: | ---: |
| `(gyökér)` | 1 | 1 db |
| `config` | 12 | 69 db |
| `dao` | 4 | 34 db |
| `docs` | 1 | 4 db |
| `i18n` | 2 | 9 db |
| `nav` | 2 | 46 db |
| `service` | 62 | 412 db |
| `ui` | 17 | 70 db |
| `util` | 2 | 7 db |

Összesen 652 automatizált egység- és integrációs teszt, 103 tesztosztályban:

| Tesztosztály | Db | Csomag | Terület |
| --- | ---: | --- | --- |
| `LoadMeasurementTest` | 1 | `(gyökér)` | teljesítménymérés |
| `AssignmentConstraintsMigrationTest` | 4 | `config` | konfiguráció, séma, migráció |
| `ChangeLogTest` | 18 | `config` | konfiguráció, séma, migráció |
| `DemoSortingHistoryTest` | 8 | `config` | konfiguráció, séma, migráció |
| `EmailCredentialStoreTest` | 5 | `config` | konfiguráció, séma, migráció |
| `ExactDecimalStorageTest` | 7 | `config` | konfiguráció, séma, migráció |
| `NavReportForeignKeyMigrationTest` | 3 | `config` | konfiguráció, séma, migráció |
| `QuarantineMigrationTest` | 2 | `config` | konfiguráció, séma, migráció |
| `SchemaConstraintsTest` | 5 | `config` | konfiguráció, séma, migráció |
| `SchemaVersionTest` | 4 | `config` | konfiguráció, séma, migráció |
| `SqlScriptTest` | 7 | `config` | konfiguráció, séma, migráció |
| `TableRebuildTest` | 4 | `config` | konfiguráció, séma, migráció |
| `WholeKilogramMigrationTest` | 2 | `config` | konfiguráció, séma, migráció |
| `DatabaseLayerIntegrationTest` | 9 | `dao` | adatelérés |
| `FinanceConfigDaoTest` | 5 | `dao` | adatelérés |
| `QueryPlanTest` | 3 | `dao` | adatelérés |
| `TimestampConventionTest` | 17 | `dao` | adatelérés |
| `DocumentationFiguresTest` | 4 | `docs` | dokumentáció |
| `I18nManagerTest` | 6 | `i18n` | többnyelvűség |
| `TranslationKeyUsageTest` | 3 | `i18n` | többnyelvűség |
| `NavReportingTest` | 36 | `nav` | NAV-kliens |
| `NavSigningTest` | 10 | `nav` | NAV-kliens |
| `A60Test` | 3 | `service` | üzleti logika |
| `AccessGuardTest` | 6 | `service` | üzleti logika |
| `AccountantTest` | 5 | `service` | üzleti logika |
| `AgreedPriceTest` | 3 | `service` | üzleti logika |
| `AuthServiceTest` | 8 | `service` | üzleti logika |
| `BackupBundleTest` | 14 | `service` | üzleti logika |
| `BackupServiceTest` | 4 | `service` | üzleti logika |
| `BadgeQueryOptimizationTest` | 4 | `service` | üzleti logika |
| `CollectionTest` | 13 | `service` | üzleti logika |
| `CompanyProfileOverdueAndPricingTest` | 4 | `service` | üzleti logika |
| `ConcurrentWarehouseWritesTest` | 8 | `service` | üzleti logika |
| `CsvExportAndDictionaryGuardTest` | 2 | `service` | üzleti logika |
| `DataSafetyTest` | 6 | `service` | üzleti logika |
| `DeliveryNotePdfExporterTest` | 1 | `service` | üzleti logika |
| `DowntimeTest` | 27 | `service` | üzleti logika |
| `EmailAttachmentFlowTest` | 6 | `service` | üzleti logika |
| `ExchangeRateTest` | 3 | `service` | üzleti logika |
| `GradeYieldTest` | 15 | `service` | üzleti logika |
| `IdleLockTest` | 2 | `service` | üzleti logika |
| `InventoryServiceAndLabelPdfTest` | 2 | `service` | üzleti logika |
| `InvoiceAccessTest` | 5 | `service` | üzleti logika |
| `InvoiceAndReversibleOrderTest` | 8 | `service` | üzleti logika |
| `InvoiceLifecycleTest` | 8 | `service` | üzleti logika |
| `LocalPutawayExchangeTest` | 22 | `service` | üzleti logika |
| `MailAttachmentVaultTest` | 9 | `service` | üzleti logika |
| `MailExportJanitorTest` | 5 | `service` | üzleti logika |
| `MultiCurrencyPricingAndPnlTest` | 2 | `service` | üzleti logika |
| `NightShiftDayTest` | 1 | `service` | üzleti logika |
| `OfflineIntegrationTest` | 2 | `service` | üzleti logika |
| `OnboardingServiceTest` | 12 | `service` | üzleti logika |
| `PayrollWorkflowTest` | 1 | `service` | üzleti logika |
| `PickListServiceTest` | 8 | `service` | üzleti logika |
| `PrepaymentInvoiceTest` | 3 | `service` | üzleti logika |
| `ProductCodeServiceTest` | 4 | `service` | üzleti logika |
| `ProvenanceChainTest` | 3 | `service` | üzleti logika |
| `PurchaseLotTest` | 15 | `service` | üzleti logika |
| `QrCodeServiceTest` | 1 | `service` | üzleti logika |
| `RawMaterialSupplyTest` | 5 | `service` | üzleti logika |
| `RoleHierarchyTest` | 3 | `service` | üzleti logika |
| `RolePermissionTest` | 3 | `service` | üzleti logika |
| `RoleWorkListTest` | 26 | `service` | üzleti logika |
| `RotaServiceTest` | 5 | `service` | üzleti logika |
| `ScannerAndOrderServiceTest` | 2 | `service` | üzleti logika |
| `ShiftHandoverTest` | 28 | `service` | üzleti logika |
| `SmartFolderTest` | 2 | `service` | üzleti logika |
| `SortingToSaleWorkflowTest` | 2 | `service` | üzleti logika |
| `StockTransitionTest` | 10 | `service` | üzleti logika |
| `StocktakeServiceTest` | 11 | `service` | üzleti logika |
| `SyncPolicyTest` | 4 | `service` | üzleti logika |
| `SyncServiceTest` | 18 | `service` | üzleti logika |
| `UiReachableWritesTest` | 5 | `service` | üzleti logika |
| `UserActionableErrorsTest` | 5 | `service` | üzleti logika |
| `V22CommsAndForkliftWorkflowTest` | 6 | `service` | üzleti logika |
| `V23NotificationsTodoAndStationTest` | 3 | `service` | üzleti logika |
| `V24OrderHandoverWorkflowTest` | 1 | `service` | üzleti logika |
| `V25RoleModulePermissionsTest` | 4 | `service` | üzleti logika |
| `VatCheckTest` | 5 | `service` | üzleti logika |
| `VatTreatmentTest` | 4 | `service` | üzleti logika |
| `Wave2MultiLineCreditNoteAndBulkTest` | 4 | `service` | üzleti logika |
| `Wave3ReceiptVaultAndAgingTest` | 3 | `service` | üzleti logika |
| `WholeKilogramWeightTest` | 5 | `service` | üzleti logika |
| `YearlyNumberingTest` | 3 | `service` | üzleti logika |
| `AccountantViewTest` | 1 | `ui` | felület |
| `AsyncUiRunnerTest` | 5 | `ui` | felület |
| `AsyncViewRefreshTest` | 5 | `ui` | felület |
| `DashboardFloorBandTest` | 2 | `ui` | felület |
| `DialogWalkthroughTest` | 5 | `ui` | felület |
| `EmailViewTest` | 1 | `ui` | felület |
| `ExchangeRateChoiceTest` | 1 | `ui` | felület |
| `RotaViewTest` | 1 | `ui` | felület |
| `ScreenWalkthroughTest` | 7 | `ui` | felület |
| `SetupWizardDialogTest` | 1 | `ui` | felület |
| `UiErrorsTest` | 5 | `ui` | felület |
| `UiFormDialogTest` | 5 | `ui` | felület |
| `UiLocalizationTest` | 6 | `ui` | felület |
| `UiParseTest` | 6 | `ui` | felület |
| `UiReliabilityTest` | 7 | `ui` | felület |
| `UncaughtErrorHandlerTest` | 4 | `ui` | felület |
| `WarehouseRefreshTest` | 8 | `ui` | felület |
| `BusinessClockTest` | 4 | `util` | segédosztályok |
| `BusinessClockUsageTest` | 3 | `util` | segédosztályok |

## 11. Fordítás és futtatás

```bash
./mvnw test                 # tesztek
./mvnw clean package        # futtatható jar: target/due-prog-03.jar
java -jar target/due-prog-03.jar
./run-mac.command           # vagy run-linux.sh / run-windows.bat
./export-submission.sh      # beadási csomag: exports/due-prog-3-wy4ind-project
```

Az indítószkriptek első futáskor Java 17-et keresnek vagy hordozható JDK-t töltenek le, és ha a
jar hiányzik vagy régebbi a forrásnál, lefordítják a programot.

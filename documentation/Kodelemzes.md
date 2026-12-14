# Kódelemzés – ReWear WMS (`due-prog-03`)

> Készítette: Czudor Attila (WY4IND) · Dunaújvárosi Egyetem, Programozás III. · 2026-12-14

[Projektterv](Projektterv.md) · [Programterv](Programterv.md) · [Adatbázisterv](Adatbazisterv.md) · [Kódelemzés](Kodelemzes.md)

Ez a dokumentum a forráskód gépi elemzésének eredményét foglalja össze. Az elemzés két forrásból
készült: a [graphify](https://pypi.org/project/graphifyy/) tudásgráfjából, amely a forrásfájlok
szintaxisfájából (AST) építi fel az osztályok, metódusok és hivatkozások hálózatát, valamint a
forrásfa közvetlen megszámolásából.

## 1. Méretek

| Mutató | Érték |
| --- | ---: |
| Fő Java-forrásfájlok | 279 |
| Fő forráskód sorai | 60494 |
| Tesztforrásfájlok | 107 |
| Tesztkód sorai | 23975 |
| Tesztosztályok (tesztmetódussal) | 103 |
| Tesztmetódusok | 652 |
| Adatbázistáblák / idegen kulcsok / indexek | 69 / 133 / 52 |
| Fordítási kulcsok | 1624 |
| Gráf csomópontjai / élei / közösségei | 6306 / 31472 / 186 |

## 2. Központi osztályok

A graphify szerint a legtöbb kapcsolattal rendelkező osztályok (ezek a rendszer fő absztrakciói):

| # | Osztály | Kapcsolatok |
| ---: | --- | ---: |
| 1 | `AppContext` | 521 |
| 2 | `DatabaseManager` | 404 |
| 3 | `I18nManager` | 292 |
| 4 | `AppPreferences` | 174 |
| 5 | `User` | 171 |
| 6 | `Invoice` | 164 |
| 7 | `RoleCode` | 127 |
| 8 | `InventoryPackage` | 125 |
| 9 | `BusinessClock` | 111 |
| 10 | `Order` | 103 |

Értelmezés:

- **`AppContext`** az összeállítási pont: minden DAO-t és szolgáltatást ez hoz létre, ezért minden
  nézet és szolgáltatás kapcsolódik hozzá. Ez szándékos (egyetlen helyen dől el, mi mit használ),
  a szolgáltatások pedig a függőségeiket tőle kapják (konstruktorban vagy beállító metódussal).
- **`DatabaseManager`** a tranzakciókezelés egyetlen bejárata.
- **`I18nManager`** minden felületi szöveg forrása.
- **`User`, `Invoice`, `InventoryPackage`, `Order`** a domén fő entitásai; a `RoleCode` a
  jogosultsági döntések alapja, a `BusinessClock` az üzleti nap (éjszakai műszak) számításáé.

## 3. Rétegek és függőségek

| Csomag | Fájlok | Hivatkozott csomagok (fájlok száma) |
| --- | ---: | --- |
| `ui` | 65 | `i18n` (54), `config` (53), `model` (42), `service` (31), `util` (20), `dao` (10), `nav` (1) |
| `service` | 59 | `model` (45), `i18n` (43), `dao` (31), `util` (29), `config` (24), `ui` (11), `nav` (1) |
| `dao` | 34 | `config` (28), `model` (27), `util` (11), `i18n` (2) |
| `config` | 31 | `dao` (20), `model` (8), `util` (7), `service` (4), `i18n` (2), `nav` (1) |
| `model` | 72 | `i18n` (2), `util` (1), `dao` (1) |
| `nav` | 10 | `model` (4), `i18n` (1), `util` (1) |
| `i18n` | 5 |  |
| `util` | 2 |  |

Megállapítások:

1. A fő irány követi a tervet: `ui → service → dao → model`; a `model` szinte csak az `i18n`-re és
   a `util`-ra hivatkozik.
2. A felület a DAO-réteg néhány beágyazott adattípusát és kivételét használja (pl.
   `InventoryPackageDao.AmbiguousQrCodeException`, `BankLedgerDao.Account`, `OrderDemandDao.Product`).
3. A szolgáltatásréteg két ponton hivatkozik a felületre: az értesítések célnézete a `MainFrame.VIEW_*`
   állandó (`OrderService`, `InventoryService`, `TransportService`, `TodoService`), a PDF-exportálók
   pedig a céglogót a `ui.LogoAssets`-ből veszik. A nézetkulcsok már az `AppModule`-ban is megvannak,
   így ez a függőség oda áthelyezhető.
4. A `dao` réteg a `config`-ra a `DatabaseManager` és a pontos decimális segédosztályok miatt hivatkozik.

## 4. A legnagyobb forrásfájlok

| Fájl | Sorok |
| --- | ---: |
| `config/SortingDemoSeeder.java` | 1112 |
| `ui/InvoicesView.java` | 1110 |
| `service/InvoiceService.java` | 1070 |
| `ui/SortingView.java` | 1030 |
| `service/OrderService.java` | 977 |
| `ui/MainFrame.java` | 945 |
| `ui/AdminView.java` | 900 |
| `ui/OrdersView.java` | 895 |
| `service/NavReportingService.java` | 785 |
| `ui/InvoiceFormDialogs.java` | 764 |
| `dao/InvoiceDao.java` | 719 |
| `config/SchemaInitializer.java` | 714 |

A legnagyobb fájlok felületi nézetek és az összeállító `AppContext`; a nagy nézetek
(`InvoicesView`, `AdminView`) további panelekre bontása a jövőbeni karbantartást könnyítené.

## 5. Megfigyelések

- A `RunState` felsorolás tartalmazza a `RECEIVED` (bevételezve) állapotot, de a begyűjtőkör
  bevételezése még nincs a szolgáltatásban megvalósítva; a kör jelenleg `RETURNED` állapotban zárul.
- A tesztek a teljes kódot lefedik csomagonként; a legtöbb teszt az üzleti logikát (`service`) ellenőrzi.
- A fordítás minden figyelmeztetést hibának vesz (`-Xlint:all -Werror`).

## 6. Az elemzés megismétlése

```bash
pip install graphifyy
graphify update .           # graphify-out/graph.json, graph.html, GRAPH_REPORT.md
```

A `graphify-out/graph.html` böngészőben megnyitva interaktívan mutatja a modulok kapcsolatait.

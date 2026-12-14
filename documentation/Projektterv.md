# Projektterv – ReWear WMS (`due-prog-03`)

> Készítette: Czudor Attila (WY4IND) · Dunaújvárosi Egyetem, Programozás III. · 2026-12-14

[Projektterv](Projektterv.md) · [Programterv](Programterv.md) · [Adatbázisterv](Adatbazisterv.md) · [Kódelemzés](Kodelemzes.md)

## 1. A projekt célja

A ReWear WMS egy asztali raktárirányítási és vállalatirányítási alkalmazás használt, válogatott
ruházati termékek (bálák, zsákok, dobozok, raklapok) nagykereskedelméhez. A program egyetlen,
helyben futó Java-alkalmazásban fogja össze a cég teljes működését: az utcai gyűjtőkonténerek
ürítésétől és az alapanyag beérkezésétől a válogatáson, a QR-kódos címkézésen és a raktározáson át
a rendelések kiszolgálásáig, a számlázásig és a NAV-adatszolgáltatásig.

A cél egy olyan rendszer, amely

- internetkapcsolat és szerver nélkül, egyetlen fájlként futtatható Windows, macOS és Linux alatt;
- minden csomagot egyedi, olvasható szerkezetű QR-kóddal azonosít és végigkövet a raktárban;
- szerepkörönként csak a szükséges funkciókat mutatja;
- magyar és angol nyelven, futás közben váltható felülettel működik;
- a pénzügyi adatokat pontos decimális számítással és auditnaplóval kezeli.

## 2. Háttér és probléma

A használtruha-nagykereskedésben a beérkező, válogatatlan alapanyagból válogatással lesznek
eladható, minőségi osztályba sorolt csomagok. A papíralapú vagy táblázatkezelős nyilvántartás nem
mutatja meg, melyik csomag hol van, mennyi készül naponta, mi van lefoglalva, és melyik rendelés
melyik számlához tartozik. A ReWear WMS ezt a folyamatot egyetlen adatbázisban, egyértelmű
csomagazonosítással teszi követhetővé.

## 3. Hatókör

### 3.1 A projekt része

A program 22 menümodult tartalmaz:

| Modul | Felület | Kategória | Feladat |
| --- | --- | --- | --- |
| Áttekintés | `DashboardView` | Alap | Napi áttekintés: készlet, rendelések, pénzügyi és termelési mutatók, grafikonok. |
| Teendők | `TodoView` | Alap | Szerepkörre szabott rendszerteendők és személyes teendők, egy kattintásos navigációval. |
| Válogatás | `SortingView` | Üzem | Válogatócsapatok, nyersanyag-igénylés, osztályozott zsákok, napi célok, állásidő. |
| Csomagfelvétel és QR | `PackageIntakeView` | Üzem | Csomagfelvétel, QR-kód generálás, mentés előtti címkeelőnézet, nyomtatás. |
| Betárolás | `TransportView` | Üzem | Címkézett csomagok mozgatása az állomásról a tárolóhelyre. |
| Összekészítés | `TransportView` | Üzem | Rendelések összekészítése a kiadózónába szkenneléssel, útvonal szerinti szedőlista. |
| Begyűjtés | `CollectionView` | Üzem | Begyűjtő furgonok, utcai konténerek, napi begyűjtőkörök, menetlevél. |
| QR Szkenner Állomás | `QrScannerView` | Üzem | QR-szkenner állomás: kézi olvasó, képfájl dekódolása, gyorsműveletek. |
| Készlet | `InventoryView` | Üzem | Készletlista szűréssel, tömeges áthelyezés és címkenyomtatás. |
| Raktárhelyek | `LocationsView` | Irányítás | Raktárhelyek (állomás, tárolóhely, kiadózóna) kezelése. |
| Kódtörzsek | `DictionariesView` | Irányítás | Kódtörzsek: célcsoport, ruhatípus, minőség, csomagtípus, árak. |
| Ügyfelek | `CustomersView` | Irányítás | Vevők és szállítók, folyószámla-kivonat, korosított kintlévőség, VIES-ellenőrzés. |
| Rendelések | `OrdersView` | Irányítás | Rendelések, foglalás, árazás, pénznemváltás, kiadás és átadás. |
| Pénzügyek | `InvoicesView` | Irányítás | Számlák, jóváírás, előleg, díjbekérő, bank, NAV, A60, pénzügyi riport. |
| Bérszámfejtés | `PayrollView` | Irányítás | Havi bérelőkészítés: alapbér, részlegek, óradíjak, műszakok, prémium. |
| Beosztás | `RotaView` | Irányítás | Heti és havi műszakbeosztás. |
| Műszakátadás | `HandoverView` | Üzem | Műszakátadási jegyzőkönyv nyitott ügyekkel. |
| Leltár | `StocktakeView` | Üzem | Leltár raktárhelyenként, eltérések és karantén. |
| Értesítések | `NotificationsView` | Kommunikáció | Automatikus üzemi értesítések és jelvények az oldalsávon. |
| Üzenetek | `MessagesView` | Kommunikáció | Csoportos szobák és közvetlen üzenetek. |
| E-mail | `EmailView` | Kommunikáció | Céges levelezőkliens mappákkal, mellékletekkel, okos mappákkal. |
| Admin és Karbantartás | `AdminView` | Adminisztráció | Felhasználók, jogosultságok, számlázási, NAV, bank, e-mail beállítások, mentés, napló. |

### 3.2 Nem része a projektnek

- Webes vagy mobil kliens; a program asztali alkalmazás.
- Valódi banki kapcsolat: a bankmodul demó- és kézi számlákkal működik.
- Az A60-as összesítő nyilatkozat benyújtása: a program csak előkészíti és CSV-be exportálja az adatokat.
- A NAV éles környezete alapértelmezésben: az adatszolgáltatás kikapcsolva, tesztkörnyezetre állítva indul.

## 4. Érintettek és szerepkörök

A jogosultságot 13 szerepkör határozza meg (`RoleCode`). A szuperadmin a
**Admin → Szerepkörök** mátrixban modulonként kapcsolhatja ki-be a hozzáférést.

| Kód | Megnevezés | Feladatkör |
| --- | --- | --- |
| `SUPER_ADMIN` | Szuperadmin | a rendszer tulajdonosa; minden modul, a jogosultsági mátrix és az e-mail beállítások |
| `ADMIN` | Adminisztrátor | minden üzleti modul és a közös adminisztrációs beállítások |
| `MANAGER` | Raktárvezető | raktár, partnerek, rendelések, pénzügy |
| `PRODUCTION_LEAD` | Termelési vezető | a válogatóüzem egésze |
| `SHIFT_LEAD` | Műszakvezető | egy műszak a csarnokban és annak beosztása |
| `HR_PAYROLL` | Bérszámfejtés és HR | bérelőkészítés, beosztás, dolgozói adatok |
| `ACCOUNTANT` | Könyvelő | számlák, partnerek és bérelőkészítés olvasása; semmit nem módosít |
| `OPERATOR` | Állomásvezető | csomagfelvétel és címkézés a kijelölt állomáson, QR-szkenner, készlet |
| `SUPPLY_DRIVER` | Alapanyag-targoncás | nyersanyag a válogatóhoz, címkézett csomag a polcra (betárolás) |
| `DELIVERY_DRIVER` | Kiszállítási targoncás | rendelések összekészítése a kiadókapuhoz és a rakodás ellenőrzése |
| `COLLECTION_DRIVER` | Begyűjtő sofőr | a hozzá rendelt utcai konténerek ürítése |
| `SORTER` | Válogató | nyersanyag igénylése, osztályozott zsákok jelentése |
| `SORTING_HELPER` | Válogatósegéd | zsákok csomagolása és továbbítása az állomásra |

## 5. Követelmények

### 5.1 Funkcionális követelmények

| Azonosító | Követelmény | Megvalósítás |
| --- | --- | --- |
| K-01 | Csomag felvétele egyedi QR-kóddal, mentés előtti címkeelőnézettel | `PackageIntakeView`, `ProductCodeService`, `InventoryService` |
| K-02 | QR-kód olvasása kézi olvasóval vagy képfájlból | `QrScannerView`, `ScannerService`, `QrCodeService` |
| K-03 | Csomagmozgások teljes naplója | `stock_movements`, `StockMovementDao` |
| K-04 | Betárolás és rendelés-összekészítés targoncás munkafelülettel | `TransportView`, `PickListService` |
| K-05 | Rendelés foglalással, egyedi árral, ellenőrzött rakodással | `OrderService` |
| K-06 | Számlázás több pénznemben, jóváírás, előleg- és díjbekérő | `InvoiceService`, `InvoiceLifecycle` |
| K-07 | MNB-árfolyam rögzítése a teljesítés napjára | `ExchangeRates`, `MnbRateSource` |
| K-08 | NAV Online Számla 3.0 adatszolgáltatás | `NavReportingService`, `nav` csomag |
| K-09 | EU-adószám ellenőrzése (VIES), A60-adatok előkészítése | `VatCheckService`, `A60Service` |
| K-10 | Válogatás: igénylés, osztályozás, csomagolás, napi célok | `SortingService`, `GradeYieldService` |
| K-11 | Begyűjtés: furgonok, konténerek, napi körök, menetlevél | `CollectionService`, `RunSheetPdfExporter` |
| K-12 | Bérelőkészítés és műszakbeosztás | `PayrollService`, `RotaService` |
| K-13 | Leltár, eltérések kezelése, karantén | `StocktakeService` |
| K-14 | Belső üzenetek, e-mail, értesítések, teendők | `ChatService`, `EmailService`, `NotificationService`, `TodoService` |
| K-15 | Szerepkör alapú hozzáférés modulonként | `RoleModuleService`, `role_module_permissions` |
| K-16 | Teljes mentés és visszaállítás ellenőrzőösszeggel | `BackupService` |
| K-17 | Kétnyelvű, futás közben bővíthető felület | `I18nManager`, `translations.csv` |

### 5.2 Nem funkcionális követelmények

- **Platform:** Java 17 vagy újabb; Windows, macOS, Linux. Az indítószkriptek szükség esetén hordozható
  JDK 17-et töltenek le, és első futáskor lefordítják a programot.
- **Adattárolás:** beágyazott SQLite adatbázis, külön szerver nélkül, bekapcsolt idegenkulcs-ellenőrzéssel.
- **Pontosság:** pénzösszegek `BigDecimal`-lel számolva, az adatbázisban pontos decimális szövegként tárolva.
- **Biztonság:** BCrypt jelszóhash, 15 perc tétlenség után képernyőzár, a NAV-kulcsok és e-mail jelszavak
  csak a futtató felhasználó által olvasható fájlban, az adatbázison kívül.
- **Használhatóság:** egységes monokróm világos/sötét téma (FlatLaf), billentyűparancsok, a nehéz
  műveletek háttérszálon, hogy a felület ne akadjon meg.
- **Nyelv:** 1624 EN/HU kulcs a `translations.csv` fájlban; új nyelv oszlopként hozzáadható.
- **Megbízhatóság:** minden adatváltozás tranzakcióban; sémaverzió és automatikus migrációk.

## 6. Technológia

| Terület | Választás | Indoklás |
| --- | --- | --- |
| Nyelv | Java 17 | Hosszú távon támogatott verzió, a tárgy követelménye |
| Felület | Swing + FlatLaf 3.5.4 | Platformfüggetlen asztali felület, modern megjelenés |
| Adatbázis | SQLite (sqlite-jdbc 3.47.1.0) | Beágyazott, egyfájlos, telepítést nem igényel |
| QR-kód | ZXing 3.5.3 | Kódolás és képből olvasás |
| PDF | OpenPDF 2.0.3 | Címkék, számlák, szedőlisták, menetlevelek, riportok |
| Grafikon | XChart 3.8.8 | Áttekintő és termelési grafikonok |
| Jelszó | jBCrypt 0.4 | Sózott, lassú jelszóhash |
| Naplózás | SLF4J 2.0.16 + Logback 1.5.12 | Napi naplófájlok |
| Build | Maven 3.9.9 (wrapper) | Telepített Maven nélkül is fordítható |
| Teszt | JUnit 5.11.3 | Egység- és integrációs tesztek |

## 7. Fejlesztési módszer

- Iteratív fejlesztés rövid, önálló lépésekben; minden lépés lefordított, tesztelt állapotban zárul.
- Verziókezelés Gittel, egyértelmű előtagú commit-üzenetekkel (`feat`, `fix`, `test`, `docs`, `chore`).
- A fordítás `-Xlint:all -Werror` beállítással fut: figyelmeztetés nem maradhat a kódban.
- A dokumentumok számadatait egy teszt (`DocumentationFiguresTest`) veti össze a forráskóddal.

## 8. Ütemezés és mérföldkövek

| # | Mérföldkő | Tartalom |
| --- | --- | --- |
| M1 | Alapok | Adatbázisséma, kódtörzsek, felhasználók és szerepkörök, bejelentkezés |
| M2 | Raktár | Csomagfelvétel QR-kóddal, címkenyomtatás, szkenner, raktárhelyek, készlet |
| M3 | Logisztika | Betárolás, rendelések, foglalás, összekészítés, ellenőrzött rakodás |
| M4 | Pénzügy | Számlázás több pénznemben, jóváírás, bank, riportok, NAV-adatszolgáltatás |
| M5 | Termelés | Válogatás, kihozatal, állásidő, műszakátadás, leltár |
| M6 | Működés | Bérelőkészítés, beosztás, kommunikáció, értesítések, teendők |
| M7 | Bővítés | ÁFA-kezelési módok, VIES, A60, könyvelői szerepkör, begyűjtés |
| M8 | Átadás | Indítószkriptek, beadási csomag, dokumentáció (2026-12-14) |

## 9. Kockázatok

| Kockázat | Hatás | Kezelés |
| --- | --- | --- |
| Adatvesztés a helyi gépen | Magas | Teljes mentés és visszaállítás ellenőrzőösszeggel, visszagörgetéssel |
| Egyidejű írás az SQLite-ba | Közepes | Az írási zár lefoglalása a döntés előtt; tranzakciók |
| Kerekítési hiba pénzösszegekben | Magas | `BigDecimal`, pontos decimális tárolás `CHECK`-feltételekkel |
| NAV-interfész változása | Közepes | Elkülönített `nav` csomag, állapotgép, tesztkörnyezet alapértelmezésben |
| Elavuló dokumentáció | Közepes | A számadatokat teszt ellenőrzi a kódhoz képest |
| Hiányzó Java a célgépen | Közepes | Az indítószkriptek hordozható JDK-t töltenek le |

## 10. Átadandó termékek

- `due-prog-03.jar` – futtatható alkalmazás minden könyvtárral.
- `run-windows.bat`, `run-mac.command`, `run-linux.sh` – indítószkriptek.
- `source/` – teljes forráskód Maven-builddel (`src/`, `pom.xml`, `mvnw`).
- Dokumentáció: Projektterv, Programterv, Adatbázisterv, Kódelemzés, API-dokumentáció (Javadoc).

## 11. A projekt számokban

| Mutató | Érték |
| --- | --- |
| Fő Java-forrásfájlok | 279 (60494 sor) |
| Tesztforrásfájlok | 107 (23975 sor) |
| Automatizált tesztek | 652, 103 osztályban |
| Adatbázistáblák | 69 |
| Menümodulok | 22 |
| Fordítási kulcsok (EN/HU) | 1624 |

Összefoglalva: 279 fő Java forrásfájl, 652 automatizált egység- és integrációs teszt
103 tesztosztályban, 69 alkalmazástábla és 22 menümodul.

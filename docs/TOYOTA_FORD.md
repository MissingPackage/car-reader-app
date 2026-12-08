# Toyota and Ford modules (brands/toyota, brands/ford)

Read-only phase 2 for Toyota / Lexus and Ford. Both are single-architecture brands on 11-bit CAN, so each is one
`ObdbBrandModule` (core `io.carreader.core.brand.obdb`): the shared `UdsBrandModule` scan, identification (ISO
14229-1 DIDs F187, F18A, F18C, F190, F191, F194, F195, F197) and DTC read (0x19 02), with the brand supplying only
data: bundled OBDb tables, the units to probe, mileage counter entries and note texts.

| Brand | Units probed (request, reply = request + 8) | Measurements |
|---|---|---|
| Toyota (`ToyotaBrandModule`) | 7E0 engine, 700 engine (2019+), 7E1 / 701 transmission, 7E2 / 7D2 hybrid control, 7E3 / 747 HV battery, 745 charging, 7B0 ABS/VSC, 7B1 drivetrain, 7B3 steering angle, 7C0 instrument cluster, 7C4 A/C, 7D0 parking brake, 780 airbag | OBDb Yaris, Yaris Cross, Corolla, C-HR, RAV4, Prius, Aygo, Auris, Camry, Highlander, bZ4X |
| Ford (`FordBrandModule`) | 7E0 PCM, 7E1 TCM, 720 IPC, 726 BCM, 760 ABS, 730 PSCM, 764 cruise/forward sensing, 7D0 APIM, 7E4 BECM, 7E2 charger, 7E6 / 7E7 electric drive, 746 DC-DC, 6F5 DC charging | OBDb Fiesta, Focus, Puma, Kuga, EcoSport, Mondeo, Transit, Transit Connect, Ranger, Mustang Mach-E, Explorer, Mustang |

Every address is a request header and "rax" of the bundled signal sets; unit names describe what OBDb reads
there (Ford's are its usual module names). On a 29-bit bus or a non-CAN car nothing is probed and the scan says so.

## Toyota: KWP2000 local identifiers on CAN

Most Toyota units before the 2019+ TNGA electronics answer KWP2000 ReadDataByLocalIdentifier (0x21, one-byte
identifier) rather than UDS 0x22. The core supports it end to end:

- `DataItem.service` (0x22 default, 0x21) and `ScaledDataItem(service = ...)`; `UdsBrandModule.readData` sends the
  right request; `UdsClient.readDataByLocalIdentifier` (implemented by `DefaultUdsClient`; other clients refuse it
  as "service not supported"); the per-refresh cache covers both services (one Toyota block feeds many values).
- 0x21 is a read service and was already on the `ReadOnlyServices` allow-list; nothing new is let through the gate.
- OBDb table format 3 adds a 24th column with the service (`ObdbSignalTable` reads formats 2 and 3); merging and
  labels keep 0x21 identifiers and 0x22 DIDs apart ("LID 28" vs "DID 0028").
- `sim` `UdsEcu.localIds` answers 0x21.

Tire pressure monitor behind the body gateway 750: reached with ISO 15765-2 extended addressing
(`EcuAddress.extendedAddress = CanExtendedAddress(0x2A, 0x2A)`): every frame to 750 starts with 0x2A (OBDb "eax")
and the answers from 758 start with 0x2A too (OBDb "tst" on most rows; ScanGauge's published Toyota TPMS filter,
https://www.scangauge.com/toyota-tpms/, checks the same byte). OBDb table format 4 adds a 25th column `eax`;
rows with an extended address only match a unit declared with that address. Only the tire pressure sub-unit is
probed: OBDb names no other 750 sub-unit.

Still not supported: Toyota's KWP2000 DTC service on older units. If a unit refuses UDS 0x19, its DTC read shows
the refusal; standard OBD-II DTCs are unaffected. No public source gives the request and answer layout Toyota uses
on CAN (searched again 2026-12-08: only K-line era notes for 0x13 / 0x18), so nothing is guessed.

## Mileage check

Entries are `ObdbCounterEntry` (role, unit, identifier, service); `ObdbCatalog.counterSources` offers one only
when every bundled table that has the row decodes it the same way (bit layout, scaling, unit; min/max and "no
value" bounds may differ). Labels are fixed per entry because tables word them differently.

- Toyota: engine copy 7E0 LID 28 (km); hybrid control 7D2 DID 1FA6 (0.1 km, Yaris Cross / bZ4X); the "odometer in
  the cluster's unit" kept at DID 0103 by 700, 701, 747 and 7D2 (byte 0 = unit, 1 km / 2 miles, then 24 bits),
  read by `ClusterUnitOdometer`, which reports miles as miles so UK and US cars convert correctly. Operating time:
  700 DID 15E8 engine run time, 7D2 DID 15E8 ready-on time. No dashboard source: OBDb has no odometer row for the
  cluster 7C0, so module copies are compared with each other (worst verdict DIFFERENCES), `CLUSTER_NOTE`.
- Ford: dashboard = cluster 720 DID 404C (0.1 km) or 6180 (older Focus), and the instrument-panel total OBDb reads at
  726 DD01; copies = DD01 in PCM 7E0, TCM 7E1, ABS 760, PSCM 730 and forward sensing 764, plus the PCM's F4A6 and
  F817 totals. Two or more units above the dashboard give "possible rolled-back odometer". 720 DD01 is a trip
  distance in OBDb and is never used.

## Ford MS-CAN

Many Ford models up to about 2015 keep the cluster and body units on the 125 kbit/s MS-CAN (OBD pins 3 and 11).

- `EcuAddress.bus` (`CanBus.HS_CAN` default, `CanBus.MS_CAN`). `AdapterInfo.canBuses` / `VehicleContext.adapterBuses`
  say which buses the adapter reaches: MS-CAN only for STN adapters whose `STDI` names an OBDLink MX, MX+ or EX
  (`AdapterProfile.MS_CAN_DEVICE`); OBDLink LX, CX and others are not assumed to have the transceiver.
- The ELM/STN driver switches with `STP 53` (ISO 15765, 11-bit, 125 kbit/s, DLC 8, OBDLink FRPM section 8.6) before
  an MS-CAN target and back with `STP 33`-`36` (the high-speed protocol found at init, `ATSP0` if none) before the
  next high-speed target. Every addressing setting is sent again after a switch. An adapter that rejects `STP 53`
  loses MS-CAN for the session, and the units on it report the error.
- Ford probes `720-B2` (cluster) and `726-B2` (BCM) when the adapter reaches MS-CAN, with the same OBDb rows as 720
  and 726 (OBDb has no bus field). Mileage: 720-B2 404C / 6180 and 726-B2 DD01 are dashboard values. Whether the
  older MS-CAN clusters answer those DIDs is not documented publicly: a refused DID is missing
  (`MS_CAN_COUNTER_READ_NOTE`).
- Notes: only powertrain answering and the adapter cannot reach MS-CAN → `MS_CAN_NOTE` (names the adapters that
  can); MS-CAN probed and still silent → `MS_CAN_SILENT_NOTE`.

## Security gateway

Both brands reuse core `SecureGatewayCheck`: a unit other than 7E0-7E7 refusing its probe or DTC read with
0x33/0x34 gives `GATEWAY_DENIED_NOTE`. No public source gives per-model dates for either brand's gateway
(a hobbyist source points to Ford models from about 2021), so the note describes what the scan saw.

## Lancia

Lancia is in the Stellantis module (WMI ZLA); OBDb has no Lancia signal set. The Ypsilon type 846 (2011-2024)
shares the Fiat 500 / Panda platform and diagnoses on 29-bit CAN, so it is read as FCA with the Fiat tables
(`sim` `StellantisScenarios.lanciaYpsilon()`); the 2024 Ypsilon is PSA-based (CMP) and is read as PSA on 11-bit
CAN. Older Lancias on 11-bit CAN (Delta 844, Musa) are probed as PSA and get `UNKNOWN_UNITS_NOTE` (see
docs/STELLANTIS.md). Whether the Zaragoza-built 2024 Ypsilon keeps the ZLA WMI is not confirmed by a public source.

## Simulator

`sim` `ToyotaFordScenarios`: `toyotaYarisHybrid()` (0x21 blocks, engine odometer copy), `toyotaCorollaUk()`
(2019+ units, odometer in miles; `odometerOffsetMiles` moves one copy), `fordFocus()` (five odometer copies;
`clusterRollbackKm` lowers cluster and BCM), `fordFiestaMsCan()` (PCM and TCM on the OBD bus, cluster and BCM on
MS-CAN, reached with an adapter profile that has `msCan`; `clusterRollbackKm` lowers them). The Yaris also has the
tire pressure monitor at 750/2A and a second sub-unit 0x40 on the same ids. The simulated adapter implements
`STP`, `STCAF`, `ATCEA` and `ATCER` and checks that flow control frames carry the address byte. Part numbers and
serials are made up; layouts follow the bundled tables. App demo cars: Toyota Yaris, Toyota Corolla (UK), Ford
Focus, Ford Focus rolled back, Ford Fiesta 2012 on MS-CAN (simulated OBDLink MX+), Lancia Ypsilon.

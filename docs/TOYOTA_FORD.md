# Toyota and Ford modules (brands/toyota, brands/ford)

Read-only phase 2 for Toyota / Lexus and Ford. Both are single-architecture brands on 11-bit CAN, so each is one
`ObdbBrandModule` (core `io.carreader.core.brand.obdb`): the shared `UdsBrandModule` scan, identification (ISO
14229-1 DIDs F187, F18A, F18C, F190, F191, F194, F195, F197) and DTC read (0x19 02, or the KWP2000 service 0x18
when the unit says 0x19 is not supported), with the brand supplying only data: bundled OBDb tables, the units to
probe, mileage counter entries and messages (`ToyotaMessages`, `FordMessages`).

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
- The generated tables carry the service in their own column; merging and labels keep 0x21 identifiers and 0x22
  DIDs apart ("LID 28" vs "DID 0028").
- `sim` `UdsEcu.localIds` answers 0x21.

Tire pressure monitor behind the body gateway 750: reached with ISO 15765-2 extended addressing
(`EcuAddress.extendedAddress = CanExtendedAddress(0x2A, 0x2A)`): every frame to 750 starts with 0x2A (OBDb "eax")
and the answers from 758 start with 0x2A too (OBDb "tst" on most rows; ScanGauge's published Toyota TPMS filter,
https://www.scangauge.com/toyota-tpms/, checks the same byte). The tables keep `eax` in its own column; rows with
an extended address only match a unit declared with that address. Only the tire pressure sub-unit is probed: OBDb
names no other 750 sub-unit. On STN adapters the driver uses `STCAF`, and falls back to the ELM327 commands
(`ATCEA`, `ATCER`) when the adapter rejects it.

Fault memory of units that do not know UDS 0x19: when a unit answers 0x19 with serviceNotSupported (0x11), the
shared scan asks the KWP2000 way, ReadDTCByStatus as ISO 14230-3 defines it (`18 00 FF 00`, then `18 02 FF 00`;
answer `58 <count>` followed by two code bytes and a status byte per code). The memory is then marked
`FaultMemory.KWP2000`: its codes are shown without a UDS state and the app never clears it. No public source says
whether Toyota's older units on CAN answer this standard form, so a real log decides; a unit that refuses both
shows the refusal, and standard OBD-II DTCs are unaffected.

## Mileage check

Entries are `ObdbCounterEntry` (role, unit, identifier, service); `ObdbCatalog.counterSources` offers one only
when every bundled table that has the row decodes it the same way (bit layout, scaling, unit; min/max and "no
value" bounds may differ). Labels are fixed per entry because tables word them differently. Each counter carries
the fit of its row for the car (`DataFit`), shown in the app.

The verdict counts independent witnesses: a control unit with a running total of its own. Several values from one
unit count once. Readings of one network value (`sharedSignal`) that agree with the reference are no witness when
the reference is the dashboard or that same value, and one witness together otherwise; above the dashboard they
are one witness together too, unless they differ from each other. A unit's own count and its copy of a network
value count once. A mileage recorded at a past event is no witness of today's mileage. "No differences found"
needs two witnesses besides the reference; with fewer the check says "not enough data".

Two more rules keep the verdict honest (`MileageAnalyzer`, `VerdictLimit`):

- "Possible rolled-back odometer" is said only against a dashboard value that was read. Without one, units that
  disagree are marked and the verdict stops at "some values differ", with the reason on screen.
- A value read through a row that is not verified for the car (`DataFit`) counts only when the car bears the row
  out (`MileageAnalyzer.confirmed`): it equals, within the tolerance, a running total read through a verified row
  or a standard PID, or another unverified running total with a different identifier and a different way from
  bits to number (24 bits of km against 32 bits of metres: two wrong decodings of different shapes do not meet).
  Two unverified rows of the same shape, or one identifier on two units, that agree only with each other are not
  counted. What was not counted is said on the row and next to the verdict.
- The reference is a confirmed value where there is one (a confirmed cluster row before an unconfirmed one; the
  highest confirmed total when there is no dashboard), so a mis-decoded row does not become the measure of the
  others.

- Toyota: engine copy 7E0 LID 28 (km); hybrid control 7D2 DID 1FA6 (0.1 km, Yaris Cross / bZ4X); the "odometer in
  the cluster's unit" kept at DID 0103 by 700, 701, 747 and 7D2 (byte 0 = unit, 1 km / 2 miles, then 24 bits),
  read by `ClusterUnitOdometer`, which reports miles as miles so UK and US cars convert correctly. Operating time:
  700 DID 15E8 engine run time, 7D2 DID 15E8 ready-on time. No dashboard source: OBDb has no odometer row for the
  cluster 7C0, so module copies are compared with each other (worst verdict DIFFERENCES), `CLUSTER_NOTE`.
  DID 0103 is the cluster's total as each unit receives it (the answer carries the cluster's display unit), so its
  readings are one network value (`sharedSignal = "toyota.0103"`), not four witnesses: a 2019+ car that returns
  nothing else gets "not enough data". Its rows count as describing the car when two tables or more have them.
  700 and 701 are the engine and transmission units that answer OBD-II on 7E8 and 7E9 (`obdResponseId`), so their
  values and PID A6 are one unit each.
- Ford: dashboard = cluster 720 DID 404C (0.1 km) or 6180 (older Focus), and the instrument-panel total OBDb reads
  at 726 DD01. Many Ford units return the odometer under DID DD01 (PCM 7E0, TCM 7E1, ABS 760, PSCM 730, forward
  sensing 764). No public source says that each unit counts for itself, so DD01 is treated as one network value
  (`sharedSignal = "ford.DD01"`): copies that agree with the dashboard are one witness, not five, and a copy that
  differs is still reported as a difference. The values a unit keeps itself are the PCM's F4A6 and F817 totals.
  So a Ford usually has one independent unit besides the dashboard and gets "not enough data" when everything
  agrees; a rolled-back cluster shows up as "some values differ" (the PCM is above the dashboard). OBDb verifies
  the Ford rows for some model years only and a European Ford VIN does not carry the model year, so on those cars
  the rows count where the car bears them out: the cluster's 404C (0.1 km) and the DD01 values (whole km) confirm
  each other, and a PCM total that stands alone above the dashboard is confirmed only by PID A6, where the car has
  it. 720 DD01 is a
  trip distance in OBDb and is never used.

## Ford: the second bus on pins 3 and 11

What OBD pins 3 and 11 carry depends on the car: MS-CAN at 125 kbit/s on many models up to about 2015 (cluster
and body units), a second high-speed bus at 500 kbit/s (HS2-CAN) on newer ones, or nothing. No model table says
which, and a frame sent at the wrong bit rate disturbs a live bus, so the driver measures before it transmits.

- `EcuAddress.bus` (`CanBus.HS_CAN` default, `CanBus.SECOND_CAN`). `AdapterInfo.canBuses` /
  `VehicleContext.adapterBuses` say which buses the adapter reaches: the second one only for STN adapters whose
  `STDI` names an OBDLink MX, MX+ or EX; OBDLink LX, CX and others are not assumed to have the transceiver.
- Before the first request to a unit on the second bus the driver listens there in receive-only mode (`STMA`, no
  acknowledge) at 125, 500 and 250 kbit/s, 400 ms each. A receiver at the wrong rate sees no valid frame, so
  traffic proves the rate. Requests go out only at a rate where valid frames were heard; the adapter's rate is
  set with `STPBR` and read back with `STPBRR`. With no traffic nothing is sent and the units there report that
  the bus was silent. The result is `VehicleContext.secondBus` (`BusActivity`: rate, frames, identifiers).
- The adapter's bus is tracked as known or unknown: a switch cannot be cancelled half-way, counts only after the
  adapter reported its preset, every addressing setting is sent again after a switch, and `close()` puts the
  adapter back on pins 6/14.
- Ford probes `720-B2` (cluster) and `726-B2` (BCM) when the adapter reaches the second bus, with the same OBDb
  rows as 720 and 726 (OBDb has no bus field). Mileage: 720-B2 404C / 6180 and 726-B2 DD01 are dashboard values.
  Whether the older MS-CAN clusters answer those DIDs is not documented publicly: a refused DID is missing
  (`MS_CAN_COUNTER_READ_NOTE`).
- Notes: only powertrain answering and the adapter cannot reach the second bus → `MS_CAN_NOTE` (names the
  adapters that can); listened and heard nothing → `SECOND_BUS_QUIET_NOTE`; probed and still silent →
  `MS_CAN_SILENT_NOTE`; a high-speed second bus → `FordMessages.SECOND_HIGH_SPEED_NOTE` with the measured rate.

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
(2019+ units, odometer in miles; `odometerOffsetMiles` moves one copy), `fordFocus()` (the DD01 copies follow the
cluster, the PCM keeps its own totals; `clusterRollbackKm` lowers the cluster and every copy of its value),
`fordFiestaMsCan()` (PCM and TCM on the OBD bus, cluster and BCM on MS-CAN at 125 kbit/s, reached with an adapter
profile that has the second transceiver; `clusterRollbackKm` lowers them), `fordSecondHighSpeedBus()` (pins 3/11
at 500 kbit/s). The Yaris also has the tire pressure monitor at 750/2A and a second sub-unit 0x40 on the same
ids. The simulated adapter implements `STP`, `STPBR`, `STMA`, `STCAF`, `ATCEA` and `ATCER`, models the bit rate
of pins 3/11 with background traffic, lost prompts and rejected commands, counts frames sent at a wrong rate
(tests require zero) and checks that flow control frames carry the address byte. Part numbers and serials are
made up; layouts follow the bundled tables. App demo cars: Toyota Yaris, Toyota Corolla (UK), Ford Focus, Ford
Focus rolled back, Ford Fiesta 2012 on MS-CAN (simulated OBDLink MX+), Lancia Ypsilon.

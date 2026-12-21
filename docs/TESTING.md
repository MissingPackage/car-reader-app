# Field testing guide (0.1.x)

## What the build does

| Area | Status |
|---|---|
| Adapter connection: Bluetooth classic (OBDLink MX+, vLinker), BLE clones, Wi-Fi (192.168.0.10:35000) | built, untested on hardware |
| Phase 1, any EU car since 2001/2004: VIN, protocol, live data (60 PIDs), stored/pending/permanent DTCs, freeze frame, readiness | tested on the simulator |
| Phase 2, VW group (MQB / MLB-evo, e.g. Passat B8 2015+, Q5 FY 2017+): control-module scan, identification, per-module DTCs, OBDb measurements; after the listed units, a search of the 11-bit range 0x700-0x769 for units the list lacks | tested on the simulator; a 2020 Q5 log (app 0.1.5) replayed as a scenario |
| VW group electric cars on MEB (Enyaq, ID.4, Q4 e-tron, ID.3...): OBD-II on 29-bit CAN, gateway and body units on 11-bit, drive and battery units on 17FC00xx; mileage from the drive unit | tested on the simulator from a 2026 Enyaq log (app 0.1.5) and the OBDb tables |
| Older VW group cars using VW TP2.0 (Passat B6/B7, early Q5 8R) | not supported: the app says so after the scan |
| Phase 2, Stellantis: PSA platform (Peugeot, Citroën, DS, Opel/Vauxhall since about 2019, PSA-based Fiat/Jeep/Lancia) on 11-bit CAN, FCA platform on 29-bit CAN (European Fiat, Alfa Romeo, Jeep) and North American Jeeps on 11-bit CAN: module scan, identification, per-module DTCs, OBDb measurements, mileage totals where OBDb has them | tested on the simulator (Peugeot 308, Fiat 500X, Citroën C4 behind a gateway) |
| Lancia: Ypsilon 846 (2011-2024) on the FCA platform with the Fiat 500 / Panda tables, 2024 Ypsilon on the PSA platform | tested on the simulator (Ypsilon 2015) |
| Phase 2, Toyota / Lexus on 11-bit CAN: module scan, identification, per-module DTCs, OBDb measurements over UDS 0x22 and KWP2000 0x21 local identifiers, mileage copies (engine, 2019+ units, miles converted) | tested on the simulator (Yaris Hybrid 2018, Corolla Hybrid 2021 UK) |
| Phase 2, Ford on 11-bit high-speed CAN: module scan, identification, per-module DTCs, OBDb measurements, mileage check: instrument panel total against the powertrain module's own totals; the DD01 odometer other units return is treated as a copy of one network value | tested on the simulator (Focus 2019, rolled-back Focus, Fiesta 2012 with body units on MS-CAN) |
| Ford second bus on pins 3/11: MS-CAN at 125 kbit/s (cluster and body units on many models up to about 2015) or a second high-speed bus on newer cars. The driver listens first and transmits only at a bit rate where it heard valid frames | tested on the simulator (Fiesta 2012, a car with a 500 kbit/s second bus, a silent second bus) with an OBDLink MX+ profile; needs an OBDLink MX, MX+ or EX, other adapters get an explanation after the scan |
| Toyota tire pressure monitor behind the body gateway 750 (CAN extended addressing) | tested on the simulator with the ELM327 and STN command sets |
| Stellantis Secure Gateway (about 2018+) | detected and explained after the scan (refused reads, or only OBD-II answering); the app cannot authenticate |
| Stellantis platform choice: a silent listen on pins 6/14 at connection tells a connector behind a gateway from one on a production bus; PSA request ids go to FCA-brand and 2017+ Opel cars only behind a gateway | tested on the simulator (Fiat Panda and Opel Astra K on a production bus) |
| Mercedes-Benz and smart: module scan, identification, per-module DTCs, verified OBDb measurements (Mercedes), cluster odometer (Mercedes). Citan and T-Class (Renault-built) get the OBD unit range only | tested on the simulator (C-Class W205, smart fortwo 453, a smart with a KWP2000 fault memory) |
| Fault codes: one state per code (active, confirmed, pending, historic, not failed) from the status byte masked with the unit's availability mask; units that only know the KWP2000 service (18 00 FF 00 / 18 02 FF 00) are read that way | tested on the simulator |
| Model year and table fit: values from a table that is not clearly this car's (other model, year not verified in OBDb, year unknown) are listed apart as "Not verified for this car" with the reason | tested on the simulator; the model year is known only for Volkswagen-group and North American VINs |
| Mileage check: dashboard mileage vs the copies in engine, gearbox and ABS units, mileage stamps of past events, gearbox drive time / engine hours and average speed (VW group from OBDb rows; OBD-II PIDs A6 and 7F on any car) | tested on the simulator, including a rolled-back Passat demo |
| Clear DTCs (OBD service 04, UDS 0x14) | off by default; enable in Settings; guarded; the records are read and saved to the audit log first and read again afterwards; a KWP2000 fault memory is never cleared; a unit that refuses 0x14 in the default session is asked once more in the extended session |
| Long coding, VW group on UDS (phase 3, [LONG_CODING.md](LONG_CODING.md)): read the coding, named settings for known unit families, byte and bit editor, write with the VW coding login, read-back check, restore of any saved coding | off by default (its own setting); guarded; the coding is saved before every write; never on emission units; needs an OBDLink (STN) adapter for the long requests; tested on the simulator only |
| Adaptations, routines, other writes | not in this build |

## Before the first drive

1. Install the APK (allow "install unknown apps" for the browser or file manager). A release build and an older
   debug build are two apps to Android: remove the old one to avoid confusing them.
2. Open the app and try "Demo: VW Passat" to see every screen without a car.
3. Pair a Bluetooth classic adapter in Android settings first; BLE adapters are found with the in-app search.

## On the car

1. Ignition on (engine off or running, car parked).
2. Connect, open Vehicle, then Fault codes, Live data, Readiness, Control modules.
3. Open Mileage check and note what it shows next to the dashboard reading.
4. Open Diagnostics log and share it or save it as a file, even when everything works. Failed attempts are kept in the same log, and the app's own debug log is at its end.

## What to report

The shared log plus: car model and year, adapter brand and model, phone model and Android version, and what
was on screen when something went wrong.

## What a real car has to confirm

Everything above was verified on a simulator written from the same public sources as the code. A shared
diagnostics log from a real car answers the open questions; the ones that matter most:

- Any car: the adapter is recognized (STN or clone), the protocol is found, the bus listen at connection ends
  within a few seconds and the scan starts normally afterwards.
- Ford with an OBDLink MX, MX+ or EX: what the log says about pins 3/11 (bit rate heard, or silence), and whether
  the cluster answers 404C or 6180 there. Whether the DD01 values in PCM, TCM, ABS and PSCM follow the cluster.
- Stellantis: what the listen on pins 6/14 found (quiet behind a gateway, or traffic), which platform was chosen,
  and whether the PSA units answer the ISO F1xx identification DIDs. On a PSA electric car, whether the D49C
  totals of the electric units ever differ from the engine unit's.
- A car whose service 09 gives no VIN (the 2008 Fiat 500 of 2026-12-21): which request the engine answers with
  its VIN, `22 F190` or `1A 90` (the log shows "VIN read with ... from ..."), or neither. If neither, the vehicle
  screen says the brand was assumed and the log has "no VIN: brand module ... assumed from the bus".
- Connecting before the ignition is on: the vehicle screen says so with one search (about 5 s on a clone), and
  "Try again" after turning the key finds the bus.
- Any adapter: after the car's ignition is cycled with the app connected, that the log shows the restart being
  noticed and the adapter set up again before the next request.
- Toyota: that the tire pressure monitor at 750/2A answers with the adapter in use; whether older units answer
  the KWP2000 fault memory read.
- Mercedes-Benz and smart: which units answer on 11-bit CAN; on a smart 451, whether the fault memory is read the
  KWP2000 way.
- Any unit that answers "response pending" (7F xx 78): that the answer arrives and the request is not repeated.
- A car with fault codes: that the state shown matches what another tool shows.
- VW group, vehicle history (docs/HISTORY.md): whether the fault records split into identifiers, whether the
  mileage and date identifiers are found (a VCDS or ODIS auto-scan of the same car names them), the airbag crash
  counters, and the Octavia service rows on years other than 2015.

## Known limits

- Mileage check: an indication, not proof. Only identifiers published in OBDb are read; gateway and door units
  are not read (no public layout). On VW-group cars, mileage stamps stored with UDS fault codes are read by the
  vehicle history and found by measurement (docs/HISTORY.md). Differences up to
  max(100 km, 1 %) are treated as normal. "Possible rolled-back odometer" needs two or more units above a
  dashboard value that was read; one unit alone (possibly a used replacement), or any disagreement on a car whose
  cluster gave no value, is shown as "some values differ". "No differences found" needs two units with a running
  total of their own besides the reference: several values from one unit, and copies of one network value, count
  once, and mileages recorded at past events do not count. With fewer the check says "not enough data". A value
  read through a table row that is not verified for the car counts only when another value of the car confirms
  how it is decoded (a verified row with the same value, or an unverified one of another identifier and shape);
  otherwise it is shown and marked as not counted. Every row shows its source (OBDb table and
  header/DID, or J1979 PID), whether it is a copy, and whether the table is verified for the car. In practice:
  a Volkswagen-group car can get every verdict; Ford, Toyota 2019+ and PSA cars often get "not enough data" or
  "some values differ" because their public data has one value of its own per car or rows verified for some
  years only.
- Model year: decoded from the VIN only where position 10 is known to carry it (Volkswagen group, North American
  VINs). For other cars the year is unknown, so rows OBDb verifies for some years only are shown under "Not
  verified for this car".
- Values outside the range the table gives are shown as read and flagged, not moved to the limit.
- The UI is in English with an Italian translation (it follows the phone language). DTC descriptions and the
  names of OBDb measurements are English only; manufacturer-specific DTCs show their SAE category and failure
  type only.
- The adapter is classified as certified only when it identifies as an STN chip (OBDLink); clones are fine for
  reading.
- Absent control modules cost about one second each during the scan. The bus listen adds a few seconds at
  connection.
- A KWP2000 fault memory gives codes without the UDS status details, and cannot be cleared from the app.

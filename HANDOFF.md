# Handoff

**Objective:** a multi-brand OBD app from one adapter. **Current:** v0.1.8 (2026-12-08; UI in English with an
Italian translation, all other repo content in English): phase 1 (standard OBD-II) + read-only phase 2 for the VW
group, the Stellantis group incl. Lancia (docs/STELLANTIS.md), Toyota / Lexus and Ford (docs/TOYOTA_FORD.md),
Mercedes-Benz and smart (docs/MERCEDES_SMART.md) + read-only mileage check. 0.1.8 fixes the findings of the
adversarial review of 0.1.3-0.1.7 (one critical, five high, ten medium, thirteen low), of a second review of
those fixes (no critical finding; driver state, the record of a clear, the mileage verdict) and of a third one of
the mileage rules alone. The fixes to the third review have not been reviewed again.
**0.1.9 (2026-12-21)** answers the first field test: an Audi Q5 2020 and a Skoda Enyaq 2026 behind a Carista EVO
(STN1151 over BLE), both with app 0.1.5 (see "Field test 1" below).
**0.1.10 (2026-12-21)** adds the read-only vehicle history for the VW group (docs/HISTORY.md): fault records with
the mileage and date found by measurement, fed to the mileage check as event stamps and put on a mileage timeline;
airbag crash counters; last oil service and inspection reset. Simulator only. Not public, so not done: the number
of service resets, whether an airbag fired, the meaning of VW extended-data records.
**0.2.1 (2026-12-21)** is the build with PRs 2, 3 and 4 merged: 0.1.9, the vehicle history and the long coding
together, for the next field test.
**0.2.2 (2026-12-21)** answers the log of a 2008 Fiat 500 1.4 (app 0.1.5, an ELM327 v1.5 clone and the Carista
EVO): see "Field test 2" below.
**Gap:** two real logs so far, from an old build; the rest is verified on the simulator and a timing model, both
written from the same public sources as the code. docs/TESTING.md lists what a real car has to confirm.

## 0.2.0: long coding, VW group (phase 3)
First write operation, docs/LONG_CODING.md. Core port `core/coding` (`LongCodingProtocol`, `CodingCatalog`,
`CodingBackupStore`, `CodingRules`), VW adapter `brands/vag/VagLongCoding` + `VagCodingCatalog`, session
`writeCoding`/`restoreCoding`, guard kind `WRITE_CODING` with permits limited to named identifiers
(`MutationRequest.identifiers`) and `SettingsPolicy` (clears and coding behind separate settings). The driver sends
requests longer than one CAN frame with `STPX` on STN adapters and refuses them elsewhere. App: "Long coding" on a
unit's screen, `CodingScreen`, backups in `files/coding-backups.txt`. Simulator only; the named settings are
REPORTED, none TESTED. Seat-belt reminder and logo are not in the catalog (no per-part source; the logo is an
adaptation). Enyaq (MEB) will refuse: SFD.

## Field test 2 (log of 2026-12-21, app 0.1.5): Fiat 500 1.4 of 2008
- One responder, the engine at 18DAF110 on CAN 29-bit; service 09 lists PID 04 only, so no VIN, no brand, no
  module: only OBD-II. 0.2.1 did the same (replayed on the simulator, `StellantisScenarios.fiat500of2008`).
  Now the core asks each OBD-II responder for its VIN with `22 F190` and `1A 90` (`UnitVinReader`); without a VIN
  the Stellantis module claims a 29-bit car with the engine at 10 as an assumption (`likelyWithoutVin`,
  `BrandChoice.ASSUMED`), the user can choose another module on the vehicle screen, and an unconfirmed brand gets
  reads only (docs/STELLANTIS.md, "Cars without a VIN").
- The clone was connected with the ignition off (battery 12.7 V, then 12.0 V once the key was turned): every OBD-II
  request of the identification ran its own automatic search, 5.3 s each on that clone, about 27 s in all. Now
  identify runs one search (`DiagnosticLink.searchProtocol`) and, with no bus, asks nothing else and shows "turn
  the ignition on" with "Try again"; the battery voltage at rest is named as the likely sign. The search found
  later updates the protocol shown and drops the connection's no-bus note. The simulator times the clone's
  searches (`SimAdapterProfile.CLONE_V15_FIELD`).
- Open: which VIN request the car answers; reading the KWP2000-era Fiat units (fault memory, identification).

## Field test 1 (logs of 2026-12-20, app 0.1.5)
- Q5, only 6 of the units found and no mileage: the Carista holds every reply until its `ATST` wait has ended and
  adds about 50 ms, so even a one-frame answer came 550 ms after a request with `ATST 7D`; 0.1.5 stopped waiting at
  500 ms and called the unit absent. Already cured by the 0.1.8 margin (adapter time + 300 ms); the simulator now
  holds replies the same way (`SimAdapterProfile.CARISTA_EVO`, `Scenarios.audiQ5Field`) and the regression test
  fails without the margin.
- Enyaq, nothing found: its OBD-II is on 29-bit CAN, so the driver mapped every 11-bit unit onto a 29-bit id or
  refused it. The driver now switches to the 11-bit preset for 11-bit units on such a car (the OBD-II ids 7DF, 7E0,
  7E1 keep their 29-bit twins). MEB drive and battery units are on VW 29-bit ids 17FC00xx answering on 17FE00xx:
  added from the OBDb Enyaq, ID.4 and Q4 e-tron tables, with explicit flow control on the full request id (automatic
  flow control only serves the 18DA scheme). Mileage on MEB: drive unit 295A, ID.4 battery 02BD; no public cluster row.
- Q5 engine refused `14 FF FF FF` with 0x11, in the extended session too (the log shows `10 03` accepted 4 s
  before). A clear refused in the default session is now asked once more in the extended one (a refusal erased
  nothing, so it is not a repeat); refused there too, the message names the OBD-II clear for emission units. The
  only fault was P008A with status 0x60 (failed since last clear, not confirmed), not visible to service 03.
- More units than the list: after the listed units the scan searches 0x700-0x769 (`VagEcus.searchRange`, answers
  0x6A higher; higher ids are answers of other units and are not sent) with one quick TesterPresent each, and a
  listed unit silent to the quick probe gets a second one with the adapter at its most patient
  (`RequestOptions.patient`: `ATAT0`, `ATST FF`).
- Diagnostics log: can be saved as a file (Android "save as") and carries the app's own debug log (last crash and
  the system log of the app's process).
- Still open from these logs: what the Q5 engine wants to clear (another session, or service 04 only); which
  responder on the Enyaq (18DAF101/03/05) is which VW unit; the MEB instrument cluster's mileage identifier.

## State
- Tests: JVM tests of core, sim and the six brand modules, app unit tests incl. Paparazzi renders (goldens are
  not committed). The full command is in the README.
- Builds handed out are release builds signed with a private key kept outside the repository (README, Build).
- Licence: OBDb-derived tables are CC BY-SA 4.0; no licence chosen yet for the rest (LICENSES.md).

## What 0.1.8 changed in behaviour
- The second CAN bus (Ford, pins 3/11) and the Stellantis platform are chosen from what the driver measured by
  listening; nothing is transmitted on a bus or with ids that were not verified first.
- `10 03` only with a stated reason, once per unit, audited. Clearing fault codes reads and saves the records
  first; KWP2000 fault memories are read and never cleared.
- Mileage: "no differences found" needs two independent units besides the reference; copies of one network value
  (Ford DD01, Toyota 0103, PSA D49C) count once and event stamps are no witnesses. "Possible rolled-back odometer"
  is said only against a dashboard value that was read. A value read through a row not verified for the car
  counts only when another value of the car confirms its decoding (`MileageAnalyzer.confirmed`: a verified row
  with the same value, or an unverified row of another identifier and shape); the reference is a confirmed value
  where there is one; the screen says what was not counted (`VerdictLimit`). Values are never clamped; a counter's ceiling is its field width.
- The driver notices an adapter restart before it transmits, keeps the measured protocol across a re-init, never
  sends a non-repeatable request on a bus state it has not just set, and uses the second bus only when the bit
  rate could be read back or heard.
- The record of a clear is complete (every record the unit returned, raw status), written to disk before the
  clear is sent, and the outcome is recorded even when the screen is closed. An extended session is always handed
  back.
- Each value says how well its table row fits the car (`DataFit`); every brand is on `ObdbBrandModule`.
- Texts have codes (`core/text`), the app translates by code.

## Toyota / Ford follow-ups
- Done (2026-12-08): Ford second bus via OBDLink MX/MX+/EX, bit rate measured by listening (`EcuAddress.bus`,
  `VehicleContext.secondBus`), Toyota tire pressure monitor 750/2A via CAN extended addressing
  (`EcuAddress.extendedAddress`, `STCAF` with `ATCEA` fallback). All verified on the simulator only.
- Units that refuse UDS 0x19 with 0x11 are asked the ISO 14230-3 way (0x18); whether Toyota's older units answer
  that form on CAN is not documented.
- Real logs decide: Ford 726 DD01 as a dashboard value and whether the DD01 values elsewhere follow the cluster;
  whether old MS-CAN clusters answer 404C / 6180; what pins 3/11 carry on each model; that an OBDLink prints the
  extended address byte with headers on (ELM327 datasheet says so); Toyota identification DIDs on pre-2019 units.

## Mercedes-Benz / smart follow-ups
- OBDb Mercedes data is thin: only rows not flagged `dbg` are bundled (12 models). The engine odometer copy (7E0
  DID 016B) is `dbg`, so the Mercedes mileage check has the cluster total only and no comparison.
- smart: every OBDb row is `dbg`, so no live data and no counters; identification and DTCs only. Platform from VIN
  positions 4-6 (451 Mercedes-style, 453 Renault-based); unknown model or no VIN: no smart unit probed.
- Citan / T-Class (model codes 415, 420) are Renault-built: OBD unit range only, no Mercedes table.
- Real logs decide: Mercedes 016B and EQA/EQB units 624 / 662, 2021+ Mercedes on 11-bit CAN, smart 453 Renault
  units' DTC and identification services, smart 451 KWP2000 fault memory; smart #1 / #3 (Geely) WMI and addresses.

## Stellantis follow-ups
- A real Stellantis log decides: what the listen on pins 6/14 finds on each platform, gateway behaviour
  (0x33/0x34 vs silence), whether PSA units answer the ISO F1xx identification DIDs.
- Accepted as designed: a European FCA-brand car (ZFA, ZAC...) behind a gateway is also asked the PSA ids, because
  the PSA-based models share those WMIs and behind a gateway only the gateway hears an id.
- PSA D49C is treated as one network value on the units that return it; no source says whether each unit counts
  for itself. A real e-208 log with differing values would settle it.
- A single frame heard during the listen on pins 6/14 counts as traffic and holds every PSA id back; a real log
  shows whether a gateway ever lets a stray frame through.
- Toyota 7D2 and 747 have no `obdResponseId`: whether they are the units that answer OBD-II on 7EA / 7EB is not
  documented, so their values and a PID A6 answer from those ids would count as two units.
- Cluster (dashboard) and ABS/airbag addresses for PSA and FCA: no public source yet.

## Next (in order)
0. Vehicle history (0.1.10): a real VW log with stored faults, compared with a VCDS/ODIS auto-scan of the same
   car, to confirm the snapshot identifiers and the measurement; then the same catalog for other brands.
1. A new log from the Q5 and the Enyaq with 0.1.9: units found by the search (their F197 names tell which VW
   address they are), MEB unit answers, the clear in the extended session. BLE GATT layout of the Carista is in the
   field logs (UART service 18F0, notify 2AF0, write 2AF1).
2. Fix what the real logs show; add their traces as simulator scenarios (regression from real data).
3. Follow-ups: KWP2000/VW TP2.0 transport for pre-MQB cars (needs an EcuAddress transport field), model year for
   European VINs (no public rule: position 10 is not reliable outside the VW group; without the year, Ford and PSA
   rows verified for some years only count in the mileage verdict only when a verified value bears them out),
   Paparazzi goldens are not committed (verify only works locally), a licence for the code.
   `MessageTemplate.parse` splits values wrongly when a value that is not the last contains the fixed text after
   it (documented and tested; messages put free text last).
4. Phase 3: long coding is in (0.2.0, simulator only). Next: one reversible cluster bit on the Q5 with an OBDLink,
   then the seat-belt reminder position for the friend's part numbers, then adaptations (separate kind and
   identifiers). VW SFD (2020+ MQB-evo, MEB) cannot be unlocked by the app.

## Fog
- Whether vLinker answers `STI` (decides "certified").
- Real model years of the test cars (OBDb variants are year-filtered).

# Handoff

**Objective:** a multi-brand OBD app from one adapter. **Current:** v0.1.8 (2026-12-08; UI in English with an
Italian translation, all other repo content in English): phase 1 (standard OBD-II) + read-only phase 2 for the VW
group, the Stellantis group incl. Lancia (docs/STELLANTIS.md), Toyota / Lexus and Ford (docs/TOYOTA_FORD.md),
Mercedes-Benz and smart (docs/MERCEDES_SMART.md) + read-only mileage check. 0.1.8 fixes the findings of the
adversarial review of 0.1.3-0.1.7 (one critical, five high, ten medium, thirteen low), of a second review of
those fixes (no critical finding; driver state, the record of a clear, the mileage verdict) and of a third one of
the mileage rules alone. The fixes to the third review have not been reviewed again.
**Gap:** no real-adapter or real-car evidence yet; everything is verified on the simulator and a timing model,
both written from the same public sources as the code. docs/TESTING.md lists what a real car has to confirm.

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
1. Collect the tester's shared logs (Passat, Q5). Check: adapter classification, protocol, VAG scan presence,
   0x78 handling, BLE GATT layout if BLE.
2. Fix what the real logs show; add their traces as simulator scenarios (regression from real data).
3. Follow-ups: KWP2000/VW TP2.0 transport for pre-MQB cars (needs an EcuAddress transport field), model year for
   European VINs (no public rule: position 10 is not reliable outside the VW group; without the year, Ford and PSA
   rows verified for some years only count in the mileage verdict only when a verified value bears them out),
   Paparazzi goldens are not committed (verify only works locally), a licence for the code.
   `MessageTemplate.parse` splits values wrongly when a value that is not the last contains the fixed text after
   it (documented and tested; messages put free text last).
4. Phase 3 (writes) only after real-car evidence: per-brand gateway research (VW SFD) first.

## Fog
- Whether vLinker answers `STI` (decides "certified").
- Real model years of the test cars (OBDb variants are year-filtered).

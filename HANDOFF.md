# Handoff

**Objective:** a multi-brand OBD app from one adapter. **Current:** v0.1.7 (UI in English with an Italian translation; all other repo content in English) (2026-12-08): phase 1
(standard OBD-II) + phase 2 for the VW group, the Stellantis group incl. Lancia (docs/STELLANTIS.md), Toyota / Lexus
and Ford (docs/TOYOTA_FORD.md), Mercedes-Benz and smart (docs/MERCEDES_SMART.md) + read-only mileage check; field
test pending on a VW Passat and an Audi Q5, no Stellantis, Toyota, Ford, Mercedes-Benz or smart car tested yet.
**Gap:** no real-adapter or real-car evidence yet; everything is verified on the simulator and a timing model.
0.1.5, 0.1.6 (Mercedes-Benz / smart) and 0.1.7 (Ford MS-CAN, Toyota tire pressure monitor via CAN extended
addressing) have not had their adversarial review yet (the owner runs it at the end of the batch).

## State
- main e144d82; release https://github.com/MissingPackage/car-reader-app/releases/tag/v0.1.0
  (APK sha256 ad10a1cc4521fbf3da4a7224b735c320c092a47ea54066383583114a46a18038, signed with app/debug.keystore).
- 251 JVM tests green (core, sim, brands/vag, app incl. 26 Paparazzi renders). Lint 0 errors.
- Each batch had an adversarial review; all critical and important findings fixed.

## Toyota / Ford follow-ups
- Done (2026-12-08): Ford MS-CAN via OBDLink MX/MX+/EX (`STP 53`, `EcuAddress.bus`), Toyota tire pressure
  monitor 750/2A via CAN extended addressing (`EcuAddress.extendedAddress`, `STCAF` / `ATCEA`), 0x21 repeated after
  "response pending". All verified on the simulator only.
- Toyota units that refuse UDS 0x19: KWP2000 DTC service, no public source for its layout on CAN yet.
- Real logs decide: Ford 726 DD01 as a dashboard value; whether old MS-CAN clusters answer 404C / 6180; that an
  OBDLink prints the extended address byte with headers on (ELM327 datasheet says so); Toyota identification DIDs
  on pre-2019 units.

## Mercedes-Benz / smart follow-ups
- OBDb Mercedes data is thin: only rows not flagged `dbg` are bundled (12 models). The engine odometer copy (7E0
  DID 016B) is `dbg`, so the Mercedes mileage check has the cluster total only and no comparison.
- smart: every OBDb row is `dbg`, so no live data and no counters; identification and DTCs only. Platform from VIN
  positions 4-6 (451 Mercedes-style, 453 Renault-based); unknown model or no VIN: no smart unit probed.
- Real logs decide: Mercedes 016B and EQA/EQB units 624 / 662, 2021+ Mercedes on 11-bit CAN, smart 453 Renault
  units' DTC and identification services; smart #1 / #3 (Geely) WMI and addresses.

## Stellantis follow-ups
- A real Stellantis log decides: platform choice for European FCA brands on 11-bit CAN, gateway behaviour
  (0x33/0x34 vs silence), whether PSA units answer the ISO F1xx identification DIDs.
- Cluster (dashboard) and ABS/airbag addresses for PSA and FCA: no public source yet.
- Migrate brands/vag to the shared core OBDb parser (core/brand/obdb, format 2) and tools/obdb generator.

## Next (in order)
1. Collect the tester's shared logs (Passat, Q5). Check: adapter classification, protocol, VAG scan presence,
   0x78 handling, BLE GATT layout if BLE.
2. Fix what the real logs show; add their traces as simulator scenarios (regression from real data).
3. Follow-ups: extended-session caching for VAG live reads (2 ignored tests in UdsReviewTest), KWP2000/VW TP2.0 transport for pre-MQB cars (needs an EcuAddress transport field),
   Paparazzi goldens are not committed (verify only works locally).
4. Phase 3 (writes) only after real-car evidence: per-brand gateway research (VW SFD) first.

## Fog
- Whether vLinker answers `STI` (decides "certified").
- Real model years of the test cars (OBDb variants are year-filtered).

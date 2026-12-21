# Stellantis module (brands/stellantis)

Read-only phase 2 for Fiat, Abarth, Alfa Romeo, Lancia, Jeep (FCA architecture) and Peugeot, Citroën, DS,
Opel/Vauxhall (PSA architecture). One `BrandModule` (`StellantisBrandModule`, id `stellantis`) on the shared
scan, built on core `PlatformBrandModule` with one `StellantisPlatform` (a `DiagnosticPlatform`) per electrical
architecture:

| Platform | Bus | Units probed (request → response) | Measurements |
|---|---|---|---|
| PSA (`PsaPlatform`) | CAN 11-bit | 6A8→688 engine, 752→652 BSI, 6A9→689 gearbox, 6B5→695 power steering, 74D→64D gear selector, 6B4→694 HV battery, 6A2→682 electric powertrain, 6A6→686 electric motor | OBDb Peugeot 208, 308, 3008, e-208 |
| FCA 29-bit (`FcaPlatform.extended`) | CAN, 29-bit diagnostic ids | 18DA10F1 engine, 18DA18F1 transmission, 18DA40F1 BCM, 18DA30F1 chassis, 18DAC7F1 tire/body unit (replies 18DAF1xx) | OBDb Fiat 500, 500X, Panda, Jeep Renegade, Compass, Cherokee, Grand Cherokee |
| FCA 11-bit (`FcaPlatform.standard`) | CAN 11-bit | 7E0 engine, 7E1 transmission, 740→4C0 and 742→4C2 tire pressure, 763→4E3 lighting, 7AB→52B telematics | OBDb Jeep Grand Cherokee, Wrangler, Gladiator |

Every address comes from the OBDb signal sets (request header and "rax"). Units no source names (ABS/ESP,
airbag, instrument cluster, ...) are not probed. Identification uses ISO 14229-1 DIDs only (F187, F18A, F18C,
F190, F191, F194, F195, F197); a unit that lacks one answers 0x31 and the value is skipped.

## Platform choice

Two kinds of request id need different care:

- FCA 29-bit ids (18DAxxF1) are in the identifier range ISO 15765 reserves for diagnostics: safe on any bus. The
  driver switches the identifier length per unit, so they are asked whatever the OBD protocol is.
- PSA ids (6A8, 752, ...) and the North American FCA 11-bit body ids are ordinary 11-bit identifiers. On a
  production bus another unit may use the same identifier for its own messages, so they are sent only to a car
  known to be of that platform, or to a connector measured to be behind a gateway.

The measurement: at connection the session listens on pins 6/14 without transmitting (`DiagnosticLink.listen`,
receive-only on STN adapters). A connector behind a gateway is silent until asked; one on a production bus
carries the car's own traffic. The result is `VehicleContext.obdBus` (`obdBusIsolated` when nothing was heard).

- PSA-brand WMI (VF3, VR3, VF7, VR7, VR1, VXK) → PSA, unless the listen heard the car's own traffic on the
  connector. A PSA-architecture car reaches the connector through the BSI or a gateway; traffic there means a
  model built on another maker's platform under a PSA-brand WMI (joint-venture city cars and vans), so no PSA id
  is sent and a silent scan gets `PRODUCTION_BUS_NOTE`. When the adapter cannot listen, the WMI decides.
- North American WMI (1C4, 1C6, 1J4, 1J8, 3C3, 3C4) → FCA only (measurements from the Jeep tables, also shown on
  Ram, Dodge and Chrysler models of those WMIs). PSA ids are never sent there. Engine and transmission (7E0, 7E1,
  ids reserved for OBD) are always asked; the body units with ordinary ids (740, 742, 763, 7AB) only when the
  connector was measured to be behind a gateway, otherwise `BODY_UNITS_HELD_NOTE` says they were not asked.
- 29-bit OBD bus → FCA.
- Other FCA-brand WMI (European Fiat, Alfa Romeo, Lancia, Jeep) → the FCA 29-bit units always; the PSA units too
  when the connector is behind a gateway (the PSA-based Jeep Avenger, Fiat 600 and 2024 Lancia Ypsilon are; an
  FCA-platform car behind a gateway gets them as well, which is accepted: only the gateway hears them). On a
  bus with unasked traffic no PSA id is sent and a silent scan gets `PRODUCTION_BUS_NOTE`; when the adapter could
  not listen, `NOT_LISTENED_NOTE`.
- Opel/Vauxhall since 2017 (W0V): PSA-platform models and the last General Motors-platform ones share the WMI, so
  PSA ids are sent only behind a gateway.
- No VIN on 11-bit CAN → nothing is probed (`NO_VIN_NOTE`).
- No VIN on 29-bit CAN → FCA (the request ids are reserved for diagnostics). See "Cars without a VIN" below.
- W0L (Opel/Vauxhall of the General Motors era) is not claimed: different architecture. A module forced onto a
  car it does not support never blames a gateway.

## Cars without a VIN

The 2008 Fiat 500 1.4 of the field log of 2026-12-21 answers OBD-II on CAN 29-bit from the engine only
(18DAF110), and its service 09 lists PID 04 alone: `09 02` gives no VIN. The core then asks every OBD-II responder
for its VIN by physical request (`UnitVinReader`): UDS `22 F190`, then KWP2000 `1A 90` (ISO 14230-3
ReadEcuIdentification, option 0x90). The log does not show which of the two the car answers, so both are asked;
the vehicle screen says where the VIN came from.

When no unit gives a VIN, `StellantisBrandModule.likelyWithoutVin` claims a car on 29-bit CAN whose engine answers
at 18DAF110. Engine address 10 is common on 29-bit cars of other makers too, so the session marks the brand
`ASSUMED`, the scan note `NO_VIN_FCA_NOTE` says so, and the vehicle screen lets the user choose another module or
none (`VehicleSession.chooseBrand`, `BY_USER`). With an assumed or user-chosen brand the session refuses unit fault
clears and coding (`BRAND_NOT_CONFIRMED`): only reads reach a car whose maker is not confirmed.

When nothing but the engine answers, `OLD_FCA_NOTE` explains the likely reason: on the Grande Punto / 500
generation many units (airbag, instrument cluster, climate control, parking sensors) are on a low-speed B-CAN on
pins 1 and 9 of the connector (forum sources and MultiECUScan adapter cables, not a Fiat document), which ordinary
adapters do not reach, and they use KWP2000 on CAN, which this module does not read yet.

## Measurements when the exact model is unknown

The VIN does not tell the model reliably in a way this app can source, so the platform's tables are merged
(`ObdbSignalTable.merged`). Rows with the same identifier, bit layout, scaling, unit and enumeration collapse
into one. When kept rows read overlapping bits of the same DID with different layouts, each stays and its name
gets its table's model, plus its model years when the variants come from the same table ("Battery voltage, BCM
(Fiat 500, up to 2019)"). Rows that still share a name get their DID.

Every value carries a `DataFit` that says how well its table row fits the car: matched, common to several model
tables, from a single model's table, in conflict between models, not verified by OBDb for the car's year
(`dbgfilter`), or year unknown. The model year is decoded from the VIN only where position 10 is known to carry
it (North American VINs here), so on European Stellantis cars rows with a `dbgfilter` are "year unknown". The app
lists everything but "matched" and "common" under "Not verified for this car" with the reason.

OBDb `fcm1` (manual flow control) is not needed: the driver sets explicit flow control for every physical 11-bit
id outside 7E0-7E7 and the adapter's automatic flow control handles 29-bit 18DAF1xx replies.

## Secure Gateway

FCA fitted a Secure Gateway Module to most vehicles from model year 2018: basic reads pass without
authentication, clearing DTCs and active tests need an AutoAuth-registered tool (ALLDATA, Bosch, NEXIQ
documentation). Tool vendors describe recent PSA-platform cars as blocking unauthenticated requests; no source
gives the per-model dates or how the gateway answers. The module therefore reports what it observes:

- `ACCESS_DENIED`: a unit other than the OBD emission units answered its presence probe or its DTC read with
  0x33 (securityAccessDenied) or 0x34 (authenticationRequired) → note `GATEWAY_DENIED_NOTE`. Refused single
  identification DIDs do not count (units often lock the VIN or serial); the probe DID F187 does, since it is
  the first request a unit gets.
- `ONLY_OPEN_UNITS_ANSWERED`: standard OBD-II answered but no brand unit did (at least 3 probed) → note
  `GATEWAY_SILENT_NOTE`, which also names the other causes (ignition, unknown addresses).

The heuristic lives in core (`SecureGatewayCheck`) so other brands can reuse it.

## Simulator

`sim` `StellantisScenarios`: `peugeot308()` (PSA, 11-bit), `fiat500x()` (FCA, 29-bit, extended-session
measurements) and `fiat500x(secureGateway = true)` (BCM answers 0x33), `citroenGatewayBlocked()` (OBD-II only),
`lanciaYpsilon()`, `fiatPandaOnProductionBus()` and `opelAstraKOnProductionBus()` (connector on a bus with
traffic, where a PSA id would collide with a unit's own message: the simulator counts such collisions and the
tests require zero).
Part numbers and serials are made up; DID layouts follow the bundled tables.

## Known gaps

- Mileage check (`StellantisCounters`): PSA engine 6A8/D49C, gearbox 6A9/D802 and the e-208 electric units'
  D49C. OBDb verifies these rows for some model years only (`dbgfilter`), which `UNVERIFIED_NOTE` tells the
  user: where the year is not known they count in the verdict only when the car bears them out (OBD-II PID A6, or
  the engine and gearbox rows, which are decoded in different ways, giving one value). With no instrument-cluster
  source there is no dashboard value, so the worst verdict is DIFFERENCES
  (enforced by the analyzer, `VerdictLimit.NO_DASHBOARD`). D49C on engine and electric units is treated as one
  network value (`sharedSignal = "psa.D49C"`): no source says each unit counts for itself.
  The PSA engine is read both at 6A8 and as the OBD-II responder 7E8: `EcuDescriptor.obdResponseId` makes the
  analyzer count it once. "No differences found" needs two units besides the reference, so a car with only
  engine and gearbox totals gets "not enough data" when they agree.
  FCA: no brand counter (Fiat rows are `dbg`; the Jeep 7E0/043B row comes from Jeep tables while the same
  WMIs cover Ram, Dodge and Chrysler).
- PSA session 0xC0 measurements (e.g. PSA engine RPM D400) are not read: the gate passes only the extended
  session, and only for a stated reason (the row declares it, or the unit refused the read with 0x7F/0x7E).
- Pre-2010 PSA/FCA cars using KWP2000 on CAN or K-line: not covered beyond the VIN (`1A 90`). The FCA units of
  that generation on the low-speed B-CAN (pins 1 and 9) are out of reach of ordinary adapters.
- DTC descriptions are the generic SAE texts; manufacturer codes show the category and failure type only.

## Lancia

OBDb has no Lancia signal set. The Ypsilon type 846 (2011-2024) shares the Fiat 500 / Panda platform and is read
on 29-bit CAN with the Fiat tables (simulator: `StellantisScenarios.lanciaYpsilon()`); the 2024 Ypsilon is
PSA-based. See docs/TOYOTA_FORD.md, section Lancia.

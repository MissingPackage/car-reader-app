# Mercedes-Benz and smart modules (brands/mercedes, brands/smart)

Read-only phase 2 for Mercedes-Benz and smart. Both reuse core `ObdbBrandModule` (`io.carreader.core.brand.obdb`):
the shared `UdsBrandModule` scan, ISO 14229-1 identification (F187, F18A, F18C, F190, F191, F194, F195, F197) and
DTC read (0x19 02, or the KWP2000 service 0x18 when the unit says 0x19 is not supported); the brands supply only
data. The WMI table sends smart (WMI `WME`) to its own group id `smart`; Mercedes-Benz WMIs (WDB, WDD, WDC, WDF,
W1K, W1N, W1V, 4JG) stay on `mercedes`.

## Mercedes-Benz (`MercedesBrandModule`)

| Unit | Request / reply | Measurements (OBDb rows not flagged `dbg`) |
|---|---|---|
| Engine | 7E0 / 7E8 | fuel tank level, fuel rail pressure, oil and radiator temperature, boost (M-Class) |
| Transmission | 7E1 / 7E9 | gear, converter slip, ATF temperature (KWP2000 0x21 blocks 30 and 34, or UDS DIDs 0230 / 0234) |
| ESP / brakes | 7E2 / 7EA | wheel speeds, accelerations, yaw rate, steering angle, brake pressure |
| Battery / energy management | 7E5 / 7ED | 12 V and 48 V voltage, HV battery state of charge, current, voltage (EQA, EQB, EQV, E, GLE, S) |
| Instrument cluster | 60A / 481 | odometer (DID 0001) |

Bundled tables: C-Class, E-Class, S-Class, G-Class, GLA, GLC, GLE, GLK, M-Class, EQA, EQB, EQV (see
`brands/mercedes/ATTRIBUTION.md`). The B-Class, CLK, SL, SLK and Viano sets have only `dbg` rows and add nothing;
CLA, EQS, EQE, GL, GLS, AMG GT, Sprinter and Vito have no rows in OBDb yet. These models still get the probed
units' identification and fault codes, and standard OBD-II data.

Only the units with at least one verified row are probed: OBDb's unverified rows add the EQA/EQB addresses 624 and
662, left out until a real log confirms them. On a 29-bit bus or a non-CAN car (older K-line models) nothing is
probed and the scan says so. A unit other than 7E0-7E7 refusing with 0x33/0x34 gives `GATEWAY_DENIED_NOTE` (core
`SecureGatewayCheck`).

### Citan and T-Class

The Citan (W415, W420) and the T-Class are built by Renault on the Kangoo platform and carry Mercedes-Benz WMIs
(for example `WDF415...`, `W1V420...`). Their control units follow Renault conventions, not the addresses in the
Mercedes tables. The module recognizes the model codes 415 and 420 in VIN positions 4-6 (`renaultBased`) and then
asks only the legislated OBD unit range (7E0-7E7), bundles no Mercedes table and no mileage source, and says so
(`RENAULT_BASED_NOTE`, `RENAULT_BASED_COUNTER_NOTE`).

### Mileage check

The dashboard source is the cluster total, 60A DID 0001 (24-bit km), verified in the C-Class set. The engine copy
(7E0 DID 016B) is flagged `dbg` in every Mercedes set and is not bundled, so the check shows the dashboard value
with `COUNTER_NOTE` and cannot reach a verdict yet ("not enough data"). A real log that confirms 016B on a few models
is the way to add the comparison (one `ObdbCounterEntry` once the generator keeps the row).

## smart (`SmartBrandModule`)

smart has two diagnostic architectures. The module picks one from the model code in VIN positions 4-6 (`platformOf`):

| Platform | Models | Units (request / reply) |
|---|---|---|
| `GEN_451` | fortwo 451 (2007-2014), incl. electric drive | 7E0 engine, 7E1 transmission, 7E5 electric drive cooling, 7E7 HV battery, 61A / 483 charger |
| `GEN_453` | fortwo / forfour 453 (2014-2024), incl. EQ | 7E0 engine, 743 / 763 cluster, 745 / 765 body control (UCH), 7E4 EV supervisor (EVC), 79B / 7BB HV battery (LBC), 792 / 793 charger |

The 453 was developed with Renault on the Twingo III platform; its units and their ids follow Renault conventions
(cluster "X07", UCH, LBC, EVC; Renault's DDT4All tool is used on it). The addresses come from the OBDb Smart-ForTwo
set. Every measurement row there is still flagged `dbg`, and its few unflagged rows are copies of the Mercedes EQA
set (7E5), so **no live data is bundled**: a smart scan reads identification and fault codes and shows
`NO_LIVE_DATA_NOTE`. There is no mileage counter either (`COUNTER_NOTE`).

The platform choice is the core `PlatformBrandModule` / `DiagnosticPlatform` port that Stellantis uses too.

Fault memory: the 451's Mercedes-era units may not know UDS 0x19. A unit that answers it with serviceNotSupported
(0x11) is asked the KWP2000 way (`18 00 FF 00`, then `18 02 FF 00`, ISO 14230-3); such a memory is shown without
UDS states and is never cleared by the app. Whether the 451 units answer this form is for a real log to confirm.

Without a VIN, or with a model code the module does not know (fortwo 450, roadster 452, forfour 454 built with
Mitsubishi), no smart unit is probed: the two architectures use different ids, and the older models use the
K-line. Standard OBD-II data is unaffected.

Not served: smart #1 and #3 (2022+, built by Geely in China). No public source gives their WMI or diagnostic
addresses yet, so they resolve to no brand and get standard OBD-II only.

## Simulator

`sim` `MercedesSmartScenarios`: `mercedesCClass()` (W205 C 220 d: engine, transmission with block 0x30, ESP, cluster
answering on 481 with the odometer), `smartFortwo453()` (engine, cluster 743 and UCH 745 with identification and
a DTC). `UdsEcu(kwpStatusRequest = ...)` makes a unit refuse 0x19 and answer the KWP2000 fault memory read
(`SmartSessionTest`). Part numbers and serials are made up. App demo cars: Mercedes-Benz C-Class, smart fortwo.

## Follow-ups (a real log decides)

- Mercedes engine odometer copy 7E0 DID 016B, and the EQA/EQB units 624 and 662.
- Whether 2021+ Mercedes models (MFA2, W206, EQS/EQE) still answer on 11-bit CAN at the OBD port.
- smart 453: which Renault units answer UDS 0x19 for DTCs and the ISO F1xx identification DIDs (older Renault
  units use KWP2000 0x17/0x18 and 0x21 0x80 instead; 0x18 is now tried, 0x17 and 0x21 0x80 are not); then the
  first verified live rows.
- Citan / T-Class: the Renault unit addresses, from a real log or a public source.
- smart #1 / #3 WMI and addresses.

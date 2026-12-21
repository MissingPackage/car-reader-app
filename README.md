# Car Reader

Multi-brand OBD diagnostics for Android, built on a shared Kotlin Multiplatform core.
Reference adapter: OBDLink MX+ (STN chip). Any ELM327-compatible adapter works for standard OBD-II.

## Architecture: ports and adapters

```
app (Android, Compose)          UI, Android transports (Bluetooth SPP, BLE, Wi-Fi), settings, dialogs
  │ uses VehicleSession (facade port)
core (KMP: jvm + android)
  session/   VehicleSession implementation: composes everything below
  guard/     WriteGuard + GatedLink: the single gate for every mutating request
  mileage/   CounterCatalog port (one per brand), CounterReader, MileageAnalyzer: cross-unit mileage check
  brand/     BrandModule port, BrandRegistry, UdsBrandModule (reusable base for UDS brands),
             obdb/ ObdbBrandModule + ObdbCatalog (reusable base for brands described by OBDb tables),
             platform/ DiagnosticPlatform + PlatformBrandModule (brands with more than one electrical architecture)
  text/      MessageTemplate, MessageSet, MessageCatalog: every text shown to the user has a code
  obd2/      SAE J1979 services, PID registry, DTC decoding
  uds/       ISO 14229 client (read services, KWP2000 fault memory read, guarded clear)
  vin/       VIN parsing, WMI → manufacturer
  link/      DiagnosticLink port + ELM327/STN driver (AT commands, CAN framing, multi-frame, bus measurement)
  transport/ Transport port (raw bytes)
brands/vag  Volkswagen group module (VW, Audi, Skoda, Seat, Cupra)
brands/stellantis  Stellantis module: PSA and FCA platform adapters (Fiat, Alfa Romeo, Lancia, Jeep, Abarth,
            Peugeot, Citroën, DS, Opel/Vauxhall), see docs/STELLANTIS.md
brands/toyota  Toyota / Lexus module (UDS 0x22 and KWP2000 0x21 local identifiers), see docs/TOYOTA_FORD.md
brands/ford    Ford module (UDS, second CAN bus on pins 3/11 measured before use), see docs/TOYOTA_FORD.md
brands/mercedes  Mercedes-Benz module (UDS and KWP2000 0x21, OBDb tables), see docs/MERCEDES_SMART.md
brands/smart   smart module: fortwo 451 (Mercedes-style) or 453 (Renault-based) units, chosen by VIN, see docs/MERCEDES_SMART.md
sim         In-process ELM327 + ECU simulator (tests and the app's demo mode)
```

Dependencies point inward: brands and the app depend on `core` ports, never the reverse.
A new brand is a new `BrandModule` (usually extending `UdsBrandModule`) registered in `BrandRegistry`. A brand
whose addresses and measurements come from OBDb extends `ObdbBrandModule` and supplies only data: its generated
tables (`tools/obdb`), the units to probe, its counter entries and its notes. All six brand modules are built this
way; a brand with several electrical architectures (Stellantis, smart) extends `PlatformBrandModule` and supplies
one `DiagnosticPlatform` per architecture.
A brand joins the mileage check by returning a `CounterCatalog` from `BrandModule.counterCatalog`: a list of
sourced counters (dashboard total, other units' totals, event stamps, operating time). Reading and comparison
are shared.

Texts: a module never builds a sentence the app has to recognize. Each module declares its messages once in a
`MessageSet` (`message("code", "English text with {0}")`); the code is the name of the Android string resource.
To add a message: declare it, add the string to `app/src/main/res/values/strings.xml` and
`values-it/strings.xml`, and run `python3 tools/gen_message_resources.py`. `MessageCatalogTest` fails until all
three agree.

## Safety

Every request whose service id can change ECU state (0x04, 0x11, 0x14, 0x27, 0x2E, 0x31, ...) is refused by
`GatedLink` unless it runs inside `WriteGuard.execute`, which requires: the setting enabled (off by default),
vehicle stationary, engine off, battery ≥ 12 V, a suitable adapter, and an explicit user confirmation.
Every attempt is audited. The app never offers remapping, emission-system changes, odometer or immobilizer
functions.

Two requests get their own rules:

- The extended diagnostic session (`10 03`) is not a read. The gate passes it only with a stated reason (the
  table row declares the session, or the unit refused the read with 0x7F/0x7E), once per unit, recorded in the
  audit log; the unit is handed back to the default session afterwards, also when the operation is cancelled or
  the answer to the session request was lost.
- Clearing fault codes (OBD service 04, UDS 0x14) erases information the car holds. It stays off by default, and
  when enabled it runs only after the records it erases were read from the car and written to the audit log on
  disk (every record the unit returned, with its raw status); they are read again afterwards, and the outcome is
  recorded even when the screen is closed meanwhile. Stored or pending codes or a freeze frame that cannot be read
  stop the clear. A KWP2000 fault memory is read and never cleared.

- Long coding (VW group, [docs/LONG_CODING.md](docs/LONG_CODING.md)) has its own setting, off by default. Before
  a coding is written the unit is read again (same part, same coding as planned) and its coding is saved to a file
  on the phone; the guard's permit covers only the coding identifiers of that unit; the coding is read back
  afterwards and any saved coding can be restored. Units that take part in emission control are never coded.

The driver does not transmit on a bus it has not measured: the second CAN bus on pins 3/11 is listened to in
receive-only mode first and used only at a bit rate where valid frames were heard, and request ids that are not
in the reserved diagnostic range are sent only to cars known to use them or to a connector measured to be behind
a gateway. An adapter that restarted (the car's ignition was cycled) is noticed before the next request and set
up again with the protocol that was measured; a request that must not be repeated is never sent on a bus state
the driver has not just set.

The mileage check does not accuse on thin evidence: "possible rolled-back odometer" needs two control units above
a dashboard value that was read, from values whose decoding is verified for the car or borne out by a verified
value of the same car. Anything less is shown as a difference, with what was not counted and why.

## Status

Version 0.2.1: phase 1 (standard OBD-II), phase 2 (read only) for the Volkswagen group, the Stellantis group
([docs/STELLANTIS.md](docs/STELLANTIS.md)), Toyota / Lexus and Ford ([docs/TOYOTA_FORD.md](docs/TOYOTA_FORD.md)),
Mercedes-Benz and smart ([docs/MERCEDES_SMART.md](docs/MERCEDES_SMART.md)), a read-only mileage check that
compares the dashboard with the other control units, and for the VW group a vehicle history (mileage and date
stored with fault codes, airbag crash counters, last service reset: [docs/HISTORY.md](docs/HISTORY.md)). 0.1.8 is
the answer to an adversarial review of 0.1.3 to 0.1.7. 0.1.9 fixes what the first field test on real cars found.
0.2.0 starts phase 3 with the long coding of VW group units ([docs/LONG_CODING.md](docs/LONG_CODING.md)); 0.2.1
brings the vehicle history and the long coding together in one build. Coding writes have not been tried on a real
car yet. See
[docs/TESTING.md](docs/TESTING.md) for what is covered and how to field-test, and
[docs/screenshots](docs/screenshots) for the screens.

Tests run against `sim`, an in-process ELM327/STN adapter and vehicle simulator (VW Passat B8, Audi Q5 FY,
Peugeot 308, Fiat 500X with and without a secure gateway, a gateway-blocked Citroën C4, a Fiat Panda and an Opel
Astra K with the connector on a production bus, Toyota Yaris and Corolla, Ford Focus, a Ford Fiesta with MS-CAN
and a Ford with a second high-speed bus, Mercedes-Benz C-Class, smart fortwo, a K-line petrol car, a clone
adapter), plus a timing-faithful adapter model for the driver and `FaultyTransport`, which splits, truncates and
garbles what the adapter sends. The simulator was written from the same public sources as the code, so it
confirms that the code does what was intended, not that the cars behave as assumed.

## Data sources and licences

Unit addresses and measurements of every brand module are derived from the community database
[OBDb](https://github.com/OBDb), © OBDb contributors, licensed under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). The derived tables
(`brands/*/src/commonMain/kotlin/**/data/Obdb*.kt`) are distributed under the same licence. Each module lists
its tables, source repositories, pinned commits and the changes made:

| Module | Attribution |
|---|---|
| Volkswagen group | [brands/vag/ATTRIBUTION.md](brands/vag/ATTRIBUTION.md) |
| Stellantis | [brands/stellantis/ATTRIBUTION.md](brands/stellantis/ATTRIBUTION.md) |
| Toyota / Lexus | [brands/toyota/ATTRIBUTION.md](brands/toyota/ATTRIBUTION.md) |
| Ford | [brands/ford/ATTRIBUTION.md](brands/ford/ATTRIBUTION.md) |
| Mercedes-Benz | [brands/mercedes/ATTRIBUTION.md](brands/mercedes/ATTRIBUTION.md) |
| smart | [brands/smart/ATTRIBUTION.md](brands/smart/ATTRIBUTION.md) |

`tools/obdb/tables.tsv` lists every bundled table with its commit and `tools/obdb/regenerate.py` rebuilds them.
The app shows the same list on its About screen, and every value shows the table it comes from.
[LICENSES.md](LICENSES.md) says what applies to which files.

## Build

JDK 17 and the Android SDK (platform 35). `./gradlew :app:assembleDebug` builds the debug APK. The tests run on
the JVM (app screens are rendered with Paparazzi):

```
./gradlew :core:jvmTest :sim:jvmTest :brands:vag:jvmTest :brands:stellantis:jvmTest :brands:toyota:jvmTest \
    :brands:ford:jvmTest :brands:mercedes:jvmTest :brands:smart:jvmTest :app:testDebugUnitTest
```

Debug builds are signed with the committed `app/debug.keystore`. That key is public, so a debug build is for
development only: anyone can sign an update that Android accepts over it.

Builds handed to other people are release builds signed with a private key that is not in the repository:

```
keytool -genkeypair -v -keystore ~/car-reader-release.jks -alias car-reader -keyalg RSA -keysize 4096 -validity 10000
CAR_READER_KEYSTORE=~/car-reader-release.jks CAR_READER_KEYSTORE_PASSWORD=... \
CAR_READER_KEY_ALIAS=car-reader CAR_READER_KEY_PASSWORD=... ./gradlew :app:assembleRelease
```

The same four values can be given as Gradle properties (`carReader.keystore`, `carReader.keystorePassword`,
`carReader.keyAlias`, `carReader.keyPassword`, for example in `~/.gradle/gradle.properties`, with the keystore
as an absolute path). Without them `assembleRelease` produces an unsigned APK, which Android refuses to install.
Keep the keystore and its passwords safe: an installed app can only be updated by a build signed with the same
key. The release build (`io.carreader.app`) and the debug build (`io.carreader.app.debug`) are two apps to
Android: they install side by side and do not share saved data.

# Vehicle history (0.1.10)

The "Vehicle history" section of the mileage screen collects, read-only, what the units remember about the car's
past, and puts every dated mileage on one timeline next to the mileage check. It is built in `core/history`
(brand-independent) with one catalog per brand (`BrandModule.historyCatalog`); only the VW group has one so far.
Nothing here writes to the car: the requests are UDS `0x19` (read DTC information), `0x22` (read data by
identifier) and `0x3E` (TesterPresent), plus an extended session (`0x10 0x03`) only when a unit refuses a read in
the default one, handed back afterwards.

## 1. Fault records with mileage and date

For each unit that reported stored faults during the scan:

1. `19 04 <DTC> FF` asks every snapshot ("freeze frame", VW "Umgebungsbedingungen") record of each fault, up to
   30 faults per unit. The answer is `DTC, status, then per record: number, count of identifiers, then
   identifier + data`.
2. The answer does not say how long each identifier's data is. The reader learns it by measurement:
   - it reads the same identifier live (`22 <DID>`): the live answer's length is the record's length;
   - an identifier the unit does not answer live is learned by asking that record alone (`19 04 <DTC> <record>`):
     the last identifier of a single record takes the rest of the answer;
   - records listed by `19 03` (snapshot identification) are asked one by one when the full answer cannot be
     split. What still cannot be split is kept raw, named, and shown as such (`HISTORY_SNAPSHOT_PARTIAL`).
3. Which identifier is the mileage and which is the date is not public for the VW group. `FieldIdentifier`
   finds them on the car: a 2-4 byte big-endian window (×1 or ×0.1 km) of the live value that equals today's
   confirmed mileage within max(20 km, 0.2 %), and a date encoding (BCD or binary, YYMMDD or YYYYMMDD) of the live
   value within 3 days of the phone's date. Two candidates that disagree mean "not found", never a guess.
   Such a value is marked `DataFit.MEASURED`. A known OBDb mileage row with the same identifier wins over the
   measurement.
4. `19 06 <DTC> FF` (extended data) is read and shown raw: VW's record meanings (occurrence counter, frequency,
   unlearning counter) are not public.

Each record's mileage becomes an `EVENT_STAMP` reading (`CounterOrigin.FaultRecord`) for the mileage check, so the
existing rules apply: a stamp above the dashboard is a `StampAboveDashboard` finding, and SUSPICIOUS needs two
independent units. Dates are only used when the phone's clock is plausible (year ≥ the build year).

## 2. Mileage timeline

`MileageTimeline` sorts every dated mileage (fault records, service resets, today) and reports a `KmDecrease` when
a later verified point is lower than an earlier one by more than the mileage tolerance (max(100 km, 1 %)). Dates in
the future or before the model year (or 2000) are left out and listed.

## 3. Airbag crash counters

The airbag unit (0x715) answers identifiers 2353-2357 with the number of crashes recorded per zone (front, driver
side, passenger side, rear, rollover), 8 bits each. The layout is the same in ten OBDb tables of the VW group
(Cupra Born and Formentor, Seat Arona, Ateca, Ibiza and Leon, Skoda Octavia, VW Jetta, Tiguan and e-Golf), so it
is used on every VW-group car; a zone the unit does not answer is shown as not supported.
A crash counter is not a deployment flag: a recorded crash need not have fired an airbag, and a replaced unit
starts from zero. No public identifier tells whether an airbag fired, or the date or mileage of the crash.
ISO 14229-1 lists Event Data Recorder identifiers (FA10-FA12); they are not read yet.

## 4. Service resets

The instrument cluster (0x714) of the Skoda Octavia answers distance and days since the last oil service
(2243, 2244) and since the last inspection (22A6 ×100 km, 22A7). From these and today's mileage the app works out
the mileage and date of the last reset. OBDb verifies these rows for model year 2015 only; on other Octavia years
and other VW-group cars (not MEB) they are shown as not verified. A value larger than the car's mileage, or a
negative or implausibly long time, is shown as implausible.
**How many times** the service was reset is not stored in any public identifier: the app can only tell the last
reset.

## What a real car has to confirm

- The snapshot identifiers of a real VW unit and whether the measurement finds the mileage and the date
  (compare with a VCDS or ODIS auto-scan of the same car, which names the "Umgebungsbedingungen" fields).
- The meaning of the extended-data records.
- The crash counters on a car with a known accident, and the service rows on Octavias of other years.

## Simulator

`HistoryScenarios.rolledBackQ5` (demo "Audi Q5, rollback seen in the fault records") is a Q5 whose dashboard
reads 98,400 km while the engine, brake and airbag units stored faults at 151,230-155,410 km: the running totals
agree with the dashboard, only the stored records show the rollback. Its VIN and snapshot identifiers (D001-D003)
are invented.

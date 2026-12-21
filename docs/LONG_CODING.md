# Long coding (VW group), phase 3

Version 0.2.0 adds the first operation that writes to a control unit: the **long coding** of VW group units on UDS
(MQB, MLB-evo, MEB). It is the feasibility study's phase 3: limited, reversible writes that all pass through the
one `WriteGuard`.

## What it does

- Reads a unit's identity (part number F187, software F189, ASAM/ODX data set F19E) and its coding (DID 0600).
- Shows the brand's **named settings** for that unit family, when the catalog has a profile whose data set or part
  number matches; otherwise only the byte and bit editor.
- Lets the user prepare changes (named settings or single bits) on screen. Nothing is sent until "Write coding".
- Writes through the guard, then reads the coding back and compares it.
- Lists every coding saved before a write and restores any of them (a restore is a write too).

## How a coding reaches a unit

`VehicleSession.writeCoding` (core, the same for every brand):

1. Refuses emission-relevant units (`CodingRules`: OBD ids 0x7E0-0x7E7 and any unit that also answers OBD-II),
   before anything else. Tampering is never offered (Regulation (EU) 2024/1257 art. 3(45)).
2. `WriteGuard.execute` with `MutationKind.WRITE_CODING`: its own setting (off by default, separate from clearing
   fault codes), vehicle stationary, engine off, battery at least 12 V, a certified adapter (STN chip), the user's
   confirmation (which shows the bytes and bits that change), the checks again.
3. Evidence, before anything is sent: the unit is read again; it must still be the same part number with the same
   coding the change was planned on, and that coding is saved as a `CodingBackup`
   (`app/.../FileCodingBackupStore`, a file in the app's storage written with `fsync`) and in the audit log. If
   either fails, the guard refuses and nothing is written.
4. The permit covers service 0x2E to that unit, and only the data identifiers the brand's protocol names
   (`LongCodingProtocol.writeIdentifiers`; VW: 0600, F198, F199). An adaptation channel, the VIN or any other
   identifier is refused at the gate even inside the approved operation.
5. The brand's protocol writes; the coding is read back; a different read-back is reported
   (`CodingVerifyException`) and the saved coding can be restored. The unit is handed back in the default session
   whatever happened, and the outcome is in the audit log.

## VW group adapter (`brands/vag/VagLongCoding`)

```
10 03                      extended session (gate permit, reason "coding")
22 F1 A5                   coding fingerprint: the workshop code the unit already holds
2E F1 98 <workshop code>   coding "login": the same workshop code, so the fingerprint does not change
2E F1 99 <YY MM DD, BCD>   date of the change (UTC)
2E 06 00 <coding>          the coding
22 06 00                   read back
10 01                      default session
```

The login and the order come from clusterleg (`coding.py`, BSD-2-Clause, https://github.com/xodq/clusterleg),
which documents that VW units refuse the coding with requestSequenceError (0x24) without F198 and F199. No
SecurityAccess (0x27) is sent. A unit that answers 0x33 to a coding write is locked: on 2020+ MQB-evo and MEB cars
(Golf 8, Octavia IV, A3 8Y, ID. models, Enyaq) that is VW's SFD protection, which only an online unlock through VW's
servers lifts. The app says so and changes nothing; it does not unlock SFD.

## Requests longer than one CAN frame

The login (9 bytes) and almost every coding are longer than an ISO 15765-2 single frame (7 bytes). An ELM327 cannot
send those. The driver sends them with the STN command `STPX d:<data>` (OBDLink Family Reference and Programming
Manual, rev. F, section 8.6: it takes the ATSH header and turns transmit segmentation on for that message only).
On an adapter without ST commands, or a unit that needs extended addressing, a long request is refused before
anything is sent (`msg_long_request_adapter`). Coding needs a certified adapter anyway, so in practice an OBDLink.

## Named settings

`VagCodingCatalog` holds profiles per unit family. Each setting has a status:

| Status | Meaning | Written by name |
|---|---|---|
| TESTED | written on a car with this profile and seen to work | yes |
| REPORTED | reported by owners or guides, not tried here | yes, the screen says so |
| CONFLICT | sources disagree on the position | no |
| LOCKED | known side effects | no |

The first profiles are the Audi first-generation virtual cockpits (A3 8V; TT 8S, A4 B9, A5 F5, Q5 FY, Q7 4M, Q2),
with positions collected by clusterleg (`features.py`). None is TESTED: no setting has been tried on a car by this
project yet. A setting can be one bit or a field of several bits with several values (`CodingSetting`), e.g. a
seat-belt reminder with "Version 1 / Version 2 / Off".

Not in the catalog yet, because no source gives their position for a part number: the seat-belt reminder (on MQB in
the instrument cluster's long coding, per owner forums) and the start-up logo (an adaptation channel of the
infotainment unit on most cars, not long coding). The byte editor can write any bit the user knows for their part
number; adaptations are not part of this phase.

## Still open

- Everything is verified on the simulator only (sim `UdsEcu`: login, sequence error, lengths, a unit that drops a
  write, a locked unit). The first real test should be a reversible bit on a cluster, with an OBDLink.
- Whether a Carista EVO (STN1151) answers `STPX` (it reports an STN id, so the driver will try; a `?` stops the
  write before the coding is sent).
- Units with coding in subsystems (VW "long coding of subsystems", e.g. some 09 body units) and adaptation
  channels.
- VW TP2.0 (pre-MQB) cars: no coding, as there is no transport for them.

# Licences

## OBDb-derived tables: CC BY-SA 4.0

The generated signal tables in `brands/*/src/commonMain/kotlin/**/data/Obdb*.kt` are derived from the community
database [OBDb](https://github.com/OBDb), © OBDb contributors, and are licensed under
[Creative Commons Attribution-ShareAlike 4.0 International](https://creativecommons.org/licenses/by-sa/4.0/)
(CC BY-SA 4.0), like their sources. Each brand module's `ATTRIBUTION.md` names the source repository, file and
commit of every table and describes the changes made; `tools/obdb/tables.tsv` is the machine-readable list and
`tools/obdb/regenerate.py` rebuilds the tables from those commits.

Anyone who redistributes these tables, changed or not, must keep the attribution and license them under
CC BY-SA 4.0 or a compatible licence.

## Everything else: no licence chosen yet

The owner has not yet chosen a licence for the rest of the repository (the Kotlin sources, the simulator, the
tools, the documents). Until a `LICENSE` file is added, that material is published for reading only and all
rights are reserved by its author; the CC BY-SA 4.0 terms above apply to the OBDb-derived tables regardless.

## Long-coding positions and the VW coding login (clusterleg, BSD-2-Clause)

The VW coding login sequence in `brands/vag/.../VagLongCoding.kt` and the named settings in
`brands/vag/.../VagCodingCatalog.kt` follow [clusterleg](https://github.com/xodq/clusterleg) (`coding.py`,
`features.py`), Copyright (c) 2026, xodq, BSD 2-Clause License. No clusterleg code is copied; the facts it documents
(identifiers, order, byte and bit positions and their status) are credited here and next to each setting.

## Third-party libraries

The app is built with Kotlin, kotlinx.coroutines, kotlinx.serialization, AndroidX and Jetpack Compose (Apache License 2.0). They are
dependencies fetched by the build, not part of this repository.

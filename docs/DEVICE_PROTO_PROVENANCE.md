# Provenance of `device.proto`

## Scope

`dishyCore/src/main/proto/device.proto` contains only the subset of Protocol Buffers definitions required by L-Shell Orbit to interoperate with the local gRPC service exposed by compatible Starlink equipment. It includes protocol names that must remain exact for wire compatibility, such as `SpaceX.API.Device`, `DishGetStatus`, and `DishGetHistory`.

The file is not presented as an official schema published or endorsed by SpaceX or Starlink.

## Observable facts in the current project copy

- The file defines a limited set of requests, responses, fields, and services used by L-Shell Orbit.
- Its earlier header records an initial version dated 2026-09-20 and a later `java_package` adjustment.
- The Android build generates Java and Kotlin bindings from this file with the standard open-source Protocol Buffers and gRPC toolchains.
- The current Java output package is `io.github.strongsand.lshell.proto`.
- Protocol identifiers required for interoperability remain in their observed technical form.

## Maintainer-provided history

The maintainer reports that the first version was created on 2026-09-20 as a minimal subset synthesized during development from the observable local service interface and community open-source references. The maintainer also reports that the later schema change was limited to `java_package` maintenance.

The original repository history was not present in the project copy used for this audit, so those historical details are recorded as **not independently verified** beyond what is consistent with the file's earlier header and current contents.

## Community reference

### Starlink telemetry and Mini 2, 2026-11-24

The local subset was checked by decoding archived `FileDescriptorSet` binaries from
[starlink-grpc-golang, commit b2e3fafdada37574e7abaa1e794d8c81dc39d858](https://github.com/clarkzjw/starlink-grpc-golang/tree/b2e3fafdada37574e7abaa1e794d8c81dc39d858/protoset).
The table records the firmware directory and SHA-256 of each `dish.protoset`.

| Firmware | Evidence | SHA-256 |
| --- | --- | --- |
| 2026.05.07.mr79787 | Historical battery field 1054, legacy battery tag 3 and enum value 3 | `5ce59f5738741905316a49ad2b389f50e2faee9aee9e4354cb17c54e1b1464d0` |
| 2026.08.26.cr85524 | `signal_quality` 1057, fixed32 | `71168d4d84d3bed3788254175fb96b7047607ca0046b4a3fbc8164d4248c6a37` |
| 2026.10.09.mr88722.2 | `power_source_stats` 1059 and alerts 54–56 | `7bcc6439b06ede80a38d003b6b50f220223a1968b4e9c3c8489b9e201e6a2b4d` |
| 2026.10.29.mr90217.1 | Full selected fields, including internal power, temperature and RF idle power off | `0d62bee3991874b314b418b46a4b7d41d1e36eaa567f01b8ea2fea335a78a177` |

The 2026.10.27.cr90079.1.58462.1 path in the archive points at the same descriptor
blob as the 10/29 path. The actual LAN device reported `2026.10.27.mr90079.1.58462.1`
on hardware `rev4_panda_prod1`. This identifies the device observation separately
from the community archive's directory names.

Status fields 1057 and 1060 are fixed32 float and varint bool, respectively.
Field 1059 is length-delimited and contains repeated packed enum source IDs (1),
battery (2), and USB-C (3). Battery scalar fields are 1, 2, 4–8 and USB-C scalar
fields are 1–4. The old battery tag 3 is reserved locally. Removed source enum 3
remains unknown in the new repeated source field. Orbit does not read legacy tag
1054 as if it were the new power-source message.

History adds consumption field 1012 (packed repeated fixed32); input power stays
1010. Thermal event codes 54, 55, 56 come from `event_log` 1011, `EventLog.events`
1, `UXEvent.reason` 2 and `start_timestamp_ns` 3. Reported reboot codes 20–23
belong to status `reboot_reason` 1032. `BootInfo.last_reason` is a separate enum.
Status config 2000 contains auto-off controls 10–13. Only response fields are
modeled locally, without apply flags or a write command.

Local `optional` scalars preserve explicit wire zero/false. The firmware in the
archived descriptors used implicit proto3 presence, so default values suppressed
by a server remain indistinguishable from omission. Selected enum fields used
as numeric codes retain their varint wire type. The project regenerates its own
bindings. See [telemetry semantics](STARLINK-TELEMETRY.md).

### Audit for new dishes, 2026-12-30

The three locally archived descriptors (05/07, 10/09 and 10/29; hashes above) were decoded again
and compared field by field with the local subset.

| Item | Descriptor evidence | Local use |
| --- | --- | --- |
| `DishBatteryStats` 1, 2, 4–8; `DishUsbcStats` 1–4 | All present in 10/29; `temperature_c` 8 is absent in 10/09 | Already modeled, complete |
| `PowerSourceStats` 1059, RF idle power-off 1060, config 10–13 | Present in 10/29; 1060 and 10–13 absent in 10/09 | Already modeled, now shown |
| `DishConfig` 4, 5, 6: power save start, duration (uint32) and mode (bool) | Present in all three | Added, read only |
| `RebootReason` 18 `MINI2_AUTO_OFF`, 19 `BATTERY_AUTO_OFF` | Present from 10/09 | Added to 20–23 |
| `EventReason` 54–56 | Present in 10/29 | Already read |
| `UXEvent.duration_ns` 4 and `severity` 1 | Present in all three | Not used: no stored meaning yet |
| `HardwareIndex` (`DeviceInfo` 16) | Routers only | Not used for dishes |
| `UsbDevice` | Router status 1037, not the dish | Not related to dish USB-C |

No field exists for USB-C or battery voltage, battery capacity, cycles or health of the dish.
`battery_health` and `average_time_to_empty` belong to `PLCStats`, another accessory. All scalar
fields above have implicit presence in the archive; local `optional` only preserves explicit
values. No descriptor names Performance, Enterprise, Mini or Rev4 dish revisions; the only Mini 2
identifier is reboot reason 18. No external source was consulted for this audit.

### Receive-only PoE addition, 2026-10-23

The maintainer supplied a router get_status observation/procedure with PoeStats
and vsns_vin. Field numbers were cross-checked against generated community
[PoeStats/PoeState bindings](https://docs.rs/starlink-grpc-client/latest/src/starlink_grpc_client/proto_bindings/space_x.api.device.rs.html)
and the [router status schema](https://github.com/clarkzjw/starlink-grpc-golang/blob/master/proto/spacex_api/device/wifi.proto).
The minimal local selection adds poe_stats=1022, dish_id=1023, PoeState and only
PoeStats.poe_state=1/vsns_vin=7. Explicit optional scalar presence keeps omitted
voltage missing; wire type/number are unchanged. No third-party implementation
code or generated source was copied. See [interpretation and limits](POE-VOLTAGE.md).

An important reference was [sparky8512/starlink-grpc-tools](https://github.com/sparky8512/starlink-grpc-tools), a community project for interacting with the local Starlink terminal gRPC service. That project is distributed under [The Unlicense](https://github.com/sparky8512/starlink-grpc-tools/blob/main/LICENSE).

This reference is identified as background for understanding the observable interface. The available project evidence does not establish that source code from `starlink-grpc-tools` was copied directly into L-Shell Orbit, so this documentation does not make that claim.

## Remaining review

Interface names and field layouts originate from an observed third-party device protocol. This document records the project's reconstruction history without claiming ownership of the underlying protocol, official publication by SpaceX, or a universal legal conclusion about interface definitions. Before an official source release, the maintainer should preserve any available original history and obtain legal advice if a definitive redistribution opinion is required.

The L-Shell Orbit project's original selection, arrangement, comments, and maintainable source contribution to this file are distributed with the project under `GPL-3.0-or-later`, to the extent those elements are licensable by the project maintainer. This statement does not claim ownership of the underlying protocol, technical identifiers, or third-party trademarks.

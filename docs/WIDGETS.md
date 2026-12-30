# Home-screen widgets

Six Glance 1.1.1 widgets. No dependency was added. The code lives in
`app/src/main/java/io/github/strongsand/lshell/`:

| File | Responsibility |
| --- | --- |
| `LShellWidgets.kt` | Six widgets, receivers and the refresh/sync actions |
| `OrbitWidgetContent.kt` | Layouts and states |
| `WidgetBitmaps.kt` | Sky map, ring, timeline and power trace masks |
| `WidgetPresentation.kt`, `WidgetDrops.kt` | Pure rules, covered by JVM tests |
| `WidgetReadingStore.kt` | Last reading and last map on disk |
| `WidgetUpdates.kt`, `WidgetRefreshWorker.kt` | Update hub, throttle and periodic refresh |
| `OrbitWidgetPreviews.kt` | Picker sample data and API 35+ generated previews |

`ObstructionWidgetReceiver` and `BeaconWidgetReceiver` kept their class names, so
installed copies survive an update. `ReportWidgetReceiver` was removed; the launcher
drops installed Report widgets.

## Widgets and data

| Widget | Cells | Data | Tap |
| --- | --- | --- | --- |
| Obstruction | 4×2, resizable from 2×2 to 4×4 | Obstructed fraction and obstruction map RPC | Antenna |
| Starlink now | 4×2 | Dish state, throughput, PoP latency | Home |
| Outages in 24 h | 4×2 | Local history rows of the last 24 hours | History |
| Power | 2×2 | Live power and stored power of the last hour | Home |
| Summary | 4×1 | State, obstruction, latency, power | Home |
| Beacon | 4×1 | Pending count and sync work state | Beacon |

- Obstruction limits (1/5/10%) match the Antenna screen. The ring shows the free
  share. The blocked direction and compass labels appear only for an oriented map.
- An outage is an offline state reported by the dish, or 100% ping loss for at least
  2 s. `UNREACHABLE` rows and connection-lost events are not outages. The History
  screen also lists connection-lost events, so its count can be higher.
- Time without rows is gray in the timeline and counts neither as outage nor as
  connected. A history that starts inside the window shows "Data since HH:mm".
- Each metric keeps its own timestamp. Beacon Mode samples carry no obstruction, so
  that value keeps its older time. Summary omits a value read over 30 minutes apart.

## States

| State | Condition |
| --- | --- |
| Loading | No reading and no attempt has failed yet |
| No dish set up | Never read, and the last attempt failed |
| Offline | The dish answered with an offline state; shows "Since HH:mm" |
| Out of range | The phone failed to reach the dish at least 1 min after the last reading |
| Stale | Reading older than 30 min: gray, "Last reading at HH:mm", refresh button |
| High obstruction | 5% or more |

Orbit uses a fixed dish address and has no "configured dish" setting, so the second
state is inferred. "Since" needs consecutive readings or stored history; otherwise it
is the first offline reading. Zero throughput and zero obstruction cannot be told
apart from a field the dish omitted, because the protocol drops default values.

## Updates

Composition never uses the network. The app and Beacon Mode hand over readings they
already made; redraws happen at most once a minute. `orbit_widget_periodic` runs every
15 minutes with one bounded read while a widget is installed. Doze may delay it, and
with it the change to the stale look. The refresh and sync buttons act without
opening the app; sync reuses `BeaconSyncWorker` and reports progress and result.

## Appearance and limits

Colors are fixed in `values/` and `values-night/widget_colors.xml` and follow the system
theme. Dark alert and stale colors were not in the design and were derived to meet
4.5:1 for text and 3:1 for shapes. Corners use the system radius on Android 12+ and
16 dp before it. Bitmaps are white masks tinted for day and night, cached by reading and
size, and share half of the RemoteViews bitmap limit. Buttons are at least 48 dp.
Large fonts and small sizes remove secondary lines.

XML previews are localized. PNG previews, used before Android 12, are in Portuguese.
Generated previews on API 35+ use the same content functions with sample data and are
subject to a system rate limit.

## Traps found on a real launcher

- `widget_circle_outline` must keep its transparent `<solid>`. `GradientDrawable` paints
  an opaque fill in a stroke-only shape that receives a color filter; as the top layer,
  it hid every area of the sky map. A resource test covers all widget shapes.
- Launchers clip overflow silently. Layouts budget the text lines (`widgetLines`) before
  choosing what to show. Starlink now never drops the title, value or unit of a metric:
  it goes from three tiles to one line per metric, then gives up the header.
- The power chart scales to the values of the hour, with a span of at least 5 W or 20%
  of the peak. Its base is not zero. Gaps stay open in the line and in the fill.
- The Beacon button is filled when records are pending, unread or the sync failed, and tonal
  otherwise. A missing count never shows the "synced" badge.

## Validation

JVM tests cover the rules, resources, contrast and translation parity. They do not
render RemoteViews. On 2026-12-29 the widgets were also rendered with Robolectric 4.16.1
(API 35, native graphics) by a harness kept outside the repository: light and dark,
several sizes, font scales 1.0 to 2.0. It reproduced the clipped texts and the hidden
map before the fix. It does not run R8 or a launcher, and it did not draw the
indeterminate spinner. Pending on a physical device: launcher sizes, TalkBack, taps,
refresh, Beacon sync, periodic work under Doze, and the picker previews.

# Icon Design - Connected A

The launcher icon is a geometric capital `A` with a cyan crossbar terminated by
two USB-like nodes. The mark represents ADB Automatic and a host-to-target USB
connection without text that would become unreadable at 48 dp.

## Palette

| Token | Value | Use |
| --- | --- | --- |
| Background | `#0B1220` | Adaptive icon background |
| Primary | `#F8FAFC` | A strokes |
| Accent | `#22D3EE` | Crossbar and USB nodes |
| Surface | `#111827` | App cards |
| Success | `#22C55E` | Completed checks |
| Warning | `#F59E0B` | Warnings |
| Error | `#EF4444` | Failures |

## Adaptive icon

- Canvas: 108 x 108 dp; safe content zone: central 66 x 66 dp
- A apex: `(54, 25)`
- A feet: `(36, 78)` and `(72, 78)`
- Stroke: 8 dp, round caps and joins
- Cyan crossbar: `y = 57`, stroke 6 dp
- Endpoint nodes: 3.2 dp radius at `(43, 57)` and `(65, 57)`
- Monochrome layer: same A path as a single-color mask

Logs and command input use a monospace font. The notification icon is a white
24 dp line-art A.


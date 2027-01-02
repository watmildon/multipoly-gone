<img width="1669" height="1374" alt="image" src="https://github.com/user-attachments/assets/962c7018-a1e8-46a7-9b8a-e21757fb8b5f" />

# Multipoly-Gone

A [JOSM](https://josm.openstreetmap.de/) plugin that detects geometrically unnecessary [multipolygon relations](https://wiki.openstreetmap.org/wiki/Relation:multipolygon) and converts them into simpler representations. It will also offer to streamline relations with `type=boundary`. Just a few clicks, and we get a tidier map.

The plugin should never change the semantics of an OSM object, only the representaton. If you find that it's clobbering things, that is a bug and I would very much like to get those fixed.

## Installation

Install through the standard JOSM plugin preferences:

1. In JOSM, open **Preferences** (F12) > **Plugins** tab
2. Click **Download list** to refresh the available plugins
3. Search for `multipoly-gone`, tick the checkbox, and click **OK**
4. Restart JOSM when prompted


## Fixing geometrically unnecessay or unusually constructed multipolygons

1. Open a data layer containing multipolygon or boundary relations
2. Open the Multipoly-Gone panel (Ctrl+Alt+M, or Windows menu > Multipoly-Gone)
3. Click **Refresh** to scan the current layer
4. The **Simplify** tab shows relations that can be simplified, with a description of what will change
5. Select a relation and click **Gone** to fix it, or **All Gone** to fix everything

Double-click a relation in the list to zoom to it, or press **K** to select and zoom to the next one (**Shift+K** for the previous one). Both keys also work while the map has the focus, and can be changed in JOSM's keyboard shortcut settings.

The box above the list shows only relations that need certain changes. For example, pick **Only joined or dissolved** and click **All Gone** to fix the straightforward ones, then review the rest one by one. While a filter is on, **All Gone** fixes only what is listed.

The **Skipped** tab shows relations that couldn't be "fixed" and why.

* **Open outer ways** that can be chained into a single closed way
* **Standalone outer rings** with no inners that don't need a relation at all
* **Touching inner/outer pairs** that can merge into a single way
* **Disconnected components** that should be separate relations
* **Self-intersecting rings** (bowties) decomposed into clean sub-rings
* **Overlapping open outer ways** consolidate overlapping open ways into sensible rings
* **Consolidated abutting inners** consolidate abutting closed ways and joined open inners into single rings
* **Replace untagged inner ways** imports sometimes add the inner and the geometry for what the inner is as two objects, we consolidate them

Relations with identity tags (`name`, `ref`, `wikidata`, etc.) are protected from being dissolved or split — only consolidation and extraction operations apply. I would love [feedback about tags that constitute "identity"](https://github.com/watmildon/multipoly-gone/issues/8). Boundaries that share ways with a neighbouring boundary keep those ways as they are.

## Replacing giant areas with collections of smaller areas

Often landuses and other features are mapped across huge swathes of the map. It is advisable to break these into more managable components and highways and other features are typical and useful breakpoints. The **Break** tab will evaluate a selected area (closed way or mulptipolygon) and offer to break things and offset them along intervening features.

1. Select the way or multipolygon you wish to break apart
2. Open the Multipoly-Gone panel (Ctrl+Alt+M, or Windows menu > Multipoly-Gone)
3. Select the **Break** tab
4. Review the suggested breaks, hit **Break**
5. Apply the JOSM simplify command if necessary

You can set which tags you think should be broken along and add estimated buffer distances in the Preferences pane of Multipoly-Gone. The set of features to break along is an open question. There is a [thread for discussing such things](https://github.com/watmildon/multipoly-gone/issues/21) are you come across new and useful ideas.

<img width="500" height="400" alt="image" src="https://github.com/user-attachments/assets/3732327d-c5d0-49ce-8f43-9c8afe0e36b1" />

## Unglue

A common incorrect mapping pattern is to attach area features (`leisure=park`, `landuse=residential`, etc) onto centerway features (`highway`, `waterway`, etc). It is tedius to unglue nodes and offset the area. The Unglue tab detects these features and offsets them away from the centerline by half the feature's width, producing cleaner geometry.

The default set of "centerline" features are `highway`, `waterway`, and `railway`, adjustable in the preferences.

Unglue All currently works off of an allowlist of tags when looking for things to unglue and offset.  The defaults are `landuse`,`leisure`,`building`,`amenity`,`natural`.

For best results, add `width`/`lanes` etc tagging to centerlines before ungluing. This give you the best shot at less cleanup.

<img width="400" height="250" alt="image" src="https://github.com/user-attachments/assets/b8913095-90cd-4159-877b-79f30e9318bf" />
<img width="250" height="250" alt="image" src="https://github.com/user-attachments/assets/a1619857-18ef-43ec-858a-fa377aa83e4f" />


## Configuration

Settings are in JOSM Preferences > Multipoly-Gone. You can customize:

* Which tags protect a relation's identity (prevent dissolve/split)
* Which relations to ignore completely, by tag (for example `boundary=administrative` or `place=island`)
* Which tags are considered insignificant for cleanup purposes (separately for multipolygons and boundaries)
* Whether to include JOSM's built-in discardable keys (TIGER, etc.)
* Which tags to break on and offsets

## Break Polygon — Offset Calculation

### 1. Road Width Resolution (priority order)

What other tags should be used and what is a reasonable "offset" for each?

| Priority | Source | Example | Width |
|----------|--------|---------|-------|
| 1 | OSM `width` tag | `width=40` | 40m |
| 2 | Typical width for the `highway` type and number of lanes | `highway=primary` + `lanes=2` | 8m |
| 3 | OSM `lanes` tag, for other features | `railway=rail` + `lanes=2` | 2 x 3.5m = 7m |
| 4 | Configured tag filters (defaults below) | `waterway=river` | 12m |
| 5 | Hardcoded fallback | *(no tags match)* | 3.5m |

If several ways form one line, the widest of them counts.

### Typical Highway Widths

Medians from real OSM data, taken from the [osm_guesstimator](https://github.com/PizzaTreeIsland/osm_guesstimator) project. These are the common types, in meters; other types such as links, cycleways and paths have their own values.

| Tag | No `lanes` tag | 1 lane | 2 lanes | 4 lanes |
|-----|------|------|------|------|
| `highway=motorway` | 12 | 6 | 7.5 | 15 |
| `highway=trunk` | 7 | 5.3 | 7.7 | 13.4 |
| `highway=primary` | 7 | 5 | 8 | 14 |
| `highway=secondary` | 6 | 5 | 8 | 14 |
| `highway=tertiary` | 5.2 | 4 | 6 | 12 |
| `highway=unclassified` | 4 | 3.5 | 5 | 12.2 |
| `highway=residential` | 5 | 4 | 9.1 | 9 |
| `highway=service` | 3 | 3 | 6 | 10 |
| `highway=track` | 2.5 | 3 | 4 | – |

### Default Tag Filter Widths

The filters decide which features are used to break along. Their widths only apply to features without a typical width, so the widths of the highways listed here have no effect at the moment. They all err on the side of being too small.

| Tag | Width (meters) |
|-----|---------------|
| `highway=motorway` | 12 |
| `highway=trunk` | 10 |
| `highway=primary` | 7 |
| `highway=secondary` | 7 |
| `highway=tertiary` | 7 |
| `highway=unclassified` | 7 |
| `highway=residential` | 7 |
| `highway=service` | 7 |
| `highway=track` | 3.5 |
| `railway` | 7 |
| `waterway=stream` | 3.5 |
| `waterway=river` | 12 |

Configured via `multipolygone.roadWidths` preference. Format: `key=value=width` entries separated by `;`.

## Translations

Help translate the plugin into your language on [Hosted Weblate](https://hosted.weblate.org/projects/multipoly-gone/).

## License

[MIT](LICENSE). The plugin jar bundles the [JTS Topology Suite](https://github.com/locationtech/jts), used under the Eclipse Distribution License 1.0, and the typical highway widths come from [osm_guesstimator](https://github.com/PizzaTreeIsland/osm_guesstimator) (MIT). Their licence texts are in [licenses/](licenses/).

The `.osm` files in [tests/](tests/) that are extracts of OpenStreetMap are © OpenStreetMap contributors, ODbL.

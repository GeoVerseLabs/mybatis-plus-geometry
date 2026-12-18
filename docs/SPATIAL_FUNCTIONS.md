# Spatial Functions: Cross-Database Differences and a Portable API

English | [简体中文](SPATIAL_FUNCTIONS_zh.md)

This document has two parts:

1. **Research report**: how the spatial functions of MySQL, MariaDB and PostgreSQL/PostGIS differ in availability, axis order, calculation model, predicate semantics and accuracy. Every result was measured on real databases.
2. **Usage guide**: how the `io.github.geoverselabs.mybatis.geometry.spatial` package hides these differences behind one consistent API, integrated with MyBatis-Plus wrappers and Spring Boot auto-configuration.

---

## Contents

- [Quick Start](#quick-start)
- [Environment and Method](#environment-and-method)
- [Findings](#findings)
  - [1. Axis order (MySQL 8 geographic SRSs)](#1-axis-order-mysql-8-geographic-srss)
  - [2. Calculation model and units](#2-calculation-model-and-units)
  - [3. Sphere distances: different default radii](#3-sphere-distances-different-default-radii)
  - [4. Ellipsoidal accuracy](#4-ellipsoidal-accuracy)
  - [5. Wrong predicate results and NULLs](#5-wrong-predicate-results-and-nulls)
  - [6. Boundary semantics of MBR predicates](#6-boundary-semantics-of-mbr-predicates)
  - [7. What an edge is: planar segment vs geodesic](#7-what-an-edge-is-planar-segment-vs-geodesic)
  - [8. Function availability](#8-function-availability)
  - [9. SRID handling](#9-srid-handling)
  - [10. Other differences](#10-other-differences)
  - [11. Version notes](#11-version-notes)
- [Design](#design)
- [Functions and the SQL Generated per Database](#functions-and-the-sql-generated-per-database)
- [MyBatis-Plus Integration](#mybatis-plus-integration)
- [Spring Boot Configuration](#spring-boot-configuration)
- [Custom Dialects](#custom-dialects)
- [Limitations](#limitations)
- [Testing](#testing)

---

## Quick Start

```java
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.*;

@Autowired Spatial sp;            // or Spatial.get(): the current default dialect

Point center = GeometryFactoryProvider.getFactory().createPoint(new Coordinate(121.4737, 31.2304));

// warehouses within 5 km, nearest first: the same code and the same result on MySQL, MariaDB and PostGIS
List<Warehouse> list = warehouseMapper.selectList(Wrappers.<Warehouse>lambdaQuery()
    .eq(Warehouse::getStatus, 1)
    .func(where(sp.nearby(column(Warehouse::getLocation), center, 5_000)))
    .func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), center))));
```

The generated SQL binds every value, and geometries are encoded in each database's storage format:

| Database | WHERE condition |
|---|---|
| MySQL | `(MBRIntersects(location, ?) AND (ST_Distance_Sphere(location, ?, 6371008.7714) <= ?))` |
| MariaDB | same as MySQL |
| PostGIS | `((location && CAST(? AS geometry)) AND ST_DWithin(CAST(location AS geography), CAST(CAST(? AS geometry) AS geography), ?, false))` |

`nearby` first filters with a conservative longitude/latitude box (`MBRIntersects` / `&&`), which a spatial index can answer. It then applies the exact spherical distance.

---

## Environment and Method

| Database | Versions |
|---|---|
| MySQL | 8.0.46 |
| MariaDB | 11.4.14, 10.5.29 |
| PostgreSQL + PostGIS | 16.4 + 3.4.3, 12.5 + 3.0.3 |

Method:

- Every function was executed as SQL on each database and compared with its documented semantics and with reference implementations:
  - topological predicates against JTS (the same DE-9IM model as GEOS/PostGIS);
  - spherical distances against the haversine formula;
  - ellipsoidal distances against Vincenty's formula, which agrees with GeographicLib, used by PostGIS `geography`, to better than 1e-9.
- These comparisons are kept as the tests `SpatialFunctionDatabaseTest` and `SpatialMybatisPlusDatabaseTest` (see [Testing](#testing)), which CI runs on all three databases.
- All numbers below are measured values.

---

## Findings

### 1. Axis order (MySQL 8 geographic SRSs)

MySQL 8 follows the EPSG definition: SRID 4326 has **latitude first**. MariaDB and PostGIS always use x = longitude.

| Operation (SRID 4326) | MySQL 8 | MariaDB | PostGIS |
|---|---|---|---|
| `ST_GeomFromText('POINT(121.5 31.2)', 4326)` | ❌ error `Latitude 121.5 out of range` | ✅ | ✅ |
| `ST_AsText(g)` | `POINT(31.2 121.5)` | `POINT(121.5 31.2)` | `POINT(121.5 31.2)` |
| `ST_X(g)` | 31.2 (the latitude) | 121.5 | 121.5 |
| `ST_AsGeoJSON` / `ST_GeomFromGeoJSON` | longitude first | longitude first | longitude first |
| Internal storage format, `ST_SRID(Point(x, y), 4326)` | longitude first | longitude first | – |

**Handled (MySQL)**:
- WKT/WKB input and output pass `'axis-order=long-lat'`. The option is harmless for SRID 0 and 3857.
- `X`/`Y` read the ordinates after relabelling to SRID 0: `ST_X(ST_SRID(g, 0))`.
- `MAKE_POINT` is `ST_SRID(Point(x, y), srid)`.

So x is the longitude on every database. Geometry parameters are bound in the internal format (4-byte SRID + WKB), which is longitude first anyway.

### 2. Calculation model and units

| | MySQL 8 (geographic SRID) | MySQL 8 (SRID 0 / projected) | MariaDB | PostGIS `geometry` | PostGIS `geography` |
|---|---|---|---|---|---|
| Model | ellipsoid | plane | **always plane** | plane | ellipsoid (default) / sphere |
| `ST_Distance` unit (4326) | metres | coordinate unit | degrees | degrees | metres |
| `ST_Area` of a 1°×1° box | 10533592108.96 m² | 1 | 1 | 1 | 10533592046.03 m² |
| Mixed SRIDs | error | error | **silently ignored** | error | – |

The same `ST_Distance(a, b)` returns metres on MySQL and degrees on MariaDB/PostGIS. The API therefore has three families:

- **No suffix** (`DISTANCE`, `AREA`, `LENGTH`, `DWITHIN`, `BUFFER`): each database's native semantics; the unit depends on the database and the SRID.
- **`_SPHERE`**: metres on a sphere of radius 6371008.7714 m (the WGS 84 mean radius), on every database.
- **`_SPHEROID`**: metres on the WGS 84 ellipsoid. MySQL uses its geographic SRS; PostGIS casts to `geography`; MariaDB cannot (see [8](#8-function-availability)).

### 3. Sphere distances: different default radii

Spherical distance from (121.5, 31.5) to (121.6, 31.6):

| Call | Result (m) | Radius |
|---|---|---|
| MySQL `ST_Distance_Sphere`, SRID 4326 | 14609.4294015 | ellipsoid mean ≈ 6371008.77 |
| MySQL `ST_Distance_Sphere`, SRID 0 | 14609.3771841 | 6370986 |
| MariaDB `ST_Distance_Sphere` | 14609.3771841 | 6370986 |
| PostGIS `ST_DistanceSphere` | 14609.4294015 | derived from the SRID's ellipsoid (4326: 6371008.77) |
| PostGIS `geography`, `use_spheroid = false` | 14609.4294015 | mean radius |

The 5 cm difference is small, but `DWITHIN_SPHERE` would disagree near the threshold.

**Handled**: MySQL and MariaDB get an explicit radius of 6371008.7714; PostGIS uses `geography` in sphere mode. The three databases agree with haversine to within 1e-3 m.

PostGIS renamed `ST_Distance_Sphere` to `ST_DistanceSphere` in 2.2 and has since removed the old name. Its third (radius) argument is missing in PostGIS 3.0.

### 4. Ellipsoidal accuracy

| From → to | MySQL `ST_Distance` (4326) | PostGIS `geography` | Difference | Relative |
|---|---|---|---|---|
| (121.5 31.5) → (121.6 31.6) | 14597.9408 | 14597.9349 | +6 mm | 4.1e-7 |
| Shanghai → Beijing | 1066681.350 | 1066676.401 | +4.95 m | 4.6e-6 |
| (0 0) → (10 10) | 1565092.277 | 1565109.099 | −16.8 m | 1.1e-5 |
| New York → Paris | 5853483.475 | 5853490.433 | −6.96 m | 1.2e-6 |
| (0 0) → (170 10) | 18455363.47 | 18455109.24 | +254 m | 1.4e-5 |
| (0 0) → (179 0.5) (nearly antipodal) | 19906498.5 | 19902751.0 | **+3.7 km** | 1.9e-4 |

- PostGIS `geography` uses GeographicLib, which agrees with Vincenty to better than 1e-9.
- MySQL approximates the geodesic distance; the error pattern matches an Andoyer–Lambert type formula. The relative error is 1e-6 to 2e-5 at ordinary distances and grows quickly near antipodal points.
- MySQL areas and lengths agree well with PostGIS:
  - area of the 1°×1° box: relative difference 6e-9;
  - length of `LINESTRING(121 31, 122 32)`: 146009.804 vs 146009.748, relative difference 3.8e-7.

### 5. Wrong predicate results and NULLs

26 exactly representable geometry pairs, in both argument orders, were compared with JTS's DE-9IM results (`predicatesFollowTheDe9imDefinitions`).

**MariaDB (10.5 and 11.4)**:

| Predicate | Case | MariaDB | Correct |
|---|---|---|---|
| `ST_Contains` / `ST_Within` | polygon and a point **on its edge** | 1 | 0 (boundary contact is not containment) |
| `ST_Contains` | polygon and a segment along its edge | 1 | 0 |
| `ST_Overlaps` | two adjacent boxes sharing an edge | 1 | 0 |
| `ST_Overlaps` | two lines crossing in an X | 1 | 0 (that is Crosses) |
| `ST_Crosses` | polygon and polygon | 11.4: NULL; 10.5: 1 | 0 |
| `ST_Crosses` | two collinear overlapping lines | 1 | 0 |
| `ST_Relate(a, b, '0********')` | dimension characters 0/1/2 | **treated as T** | by dimension |

`ST_Relate` patterns made only of T, F and * are evaluated correctly.

**MySQL 8** returns **NULL** from `ST_Crosses`, `ST_Overlaps` and `ST_Touches` wherever OGC defines false:
- `ST_Crosses` with a polygon first or a point second;
- `ST_Overlaps` of different dimensions;
- `ST_Touches` of two points;
- any empty geometry.

NULL acts as false in `WHERE`, but `NOT ST_Crosses(...)` then drops those rows. `ST_Crosses(polygon, line)` for a line crossing the polygon should be 1, since OGC crosses is symmetric, but MySQL returns NULL.

**Handled**:

- **MariaDB**:
  - `CONTAINS`, `WITHIN`, `COVERS` and `COVERED_BY` use their DE-9IM patterns through `ST_Relate`.
  - `CROSSES` and `OVERLAPS` pick the pattern from the dimensions of their arguments.
  - The line/line cases need the dimension of the interiors' intersection. Because MariaDB ignores dimension characters, it comes from `ST_Dimension(ST_Intersection(a, b))`: the boundaries of lines are only points, so a line in the intersection lies in both interiors.
  - `relate()` with a pattern containing 0/1/2 throws `UnsupportedSpatialFunctionException` rather than returning wrong rows.
- **MySQL**:
  - `COALESCE(...)` turns those NULLs into 0.
  - `CROSSES` also evaluates the swapped call, relying on its symmetry.
  - NULL arguments still give NULL, as the native functions do.
- **Both**: each rewritten predicate is prefixed with `MBRIntersects(a, b) AND`, a necessary condition the optimizer answers from a spatial index. `EXPLAIN` showed a bare `COALESCE(...)` or `ST_Relate(...)` scanning the whole table (`type=ALL`); with the prefix it is a range scan again (`type=range`).

After the rewrite, MySQL, MariaDB 10.5/11.4 and PostGIS 3.0/3.4 match JTS on every case.

### 6. Boundary semantics of MBR predicates

Box `(0 0, 2 2)` and the point `POINT(0 1)` on its edge:

| | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| contains (box ⊇ point) | `MBRContains` = 0 | `MBRContains` = 1 | `~` = 1 |
| within (point ⊆ box) | `MBRWithin` = 0 | `MBRWithin` = **0** | `@` = 1 |
| boundary-inclusive contains/within | `MBRCovers` / `MBRCoveredBy` = 1 | none | – |

MariaDB's `MBRContains` includes the boundary while its `MBRWithin` does not, so the two contradict each other.

**Handled**: `MBR_CONTAINS` and `MBR_WITHIN` are **boundary-inclusive** everywhere, as in PostGIS and as a prefilter needs:
- MySQL uses `MBRCovers` / `MBRCoveredBy`;
- MariaDB uses `MBRContains(a, b)` / `MBRContains(b, a)`.

### 7. What an edge is: planar segment vs geodesic

For geographic SRIDs MySQL treats polygon edges as **geodesics**, as PostGIS `geography` does. PostGIS `geometry` and MariaDB treat them as **straight lines in the longitude/latitude plane**. A geodesic edge along a parallel bulges towards the pole. For `POLYGON((121 31, 122 31, 122 32, 121 32, 121 31))`:

| Point | MySQL 4326 `ST_Contains` | PostGIS `geometry` | PostGIS `geography` intersects |
|---|---|---|---|
| (121.5, 31.0005) | 0 | 1 | 0 |
| (121.5, 32.0005) | 1 | 0 | 1 |
| (121.5, 31.5) | 1 | 1 | 1 |

For a 1° edge the two readings differ by up to about 0.001° (about 100 m). Edges along meridians are geodesics anyway, so they do not differ.

The API **keeps each database's native edges**: making MySQL planar would need `ST_SRID(col, 0)` on the column, which disables the spatial index. If you need identical results:
- wrap the column yourself on MySQL with `setSrid(column, 0)`, giving up the index;
- or keep polygon edges short enough that the difference does not matter.

### 8. Function availability

| Function | MySQL 8.0 | MariaDB 10.5–11.4 | PostGIS 3.x |
|---|---|---|---|
| `ST_Covers` / `ST_CoveredBy` | ❌ | ❌ (emulated with `ST_Relate`) | ✅ |
| `ST_Relate(a, b, pattern)` | ❌ | ⚠️ dimension characters read as T | ✅ |
| `ST_DWithin` | ❌ (emulated with `ST_Distance <=`) | ❌ (same) | ✅ |
| `ST_Transform` | ✅ (e.g. 4326→3857; SRSs without TOWGS84 such as 4490 fail) | ❌ | ✅ |
| `ST_IsValid` | ✅ | ❌ | ✅ |
| `ST_MakeValid` | ❌ | ❌ | ✅ |
| `ST_Simplify` | ✅ (fails for geographic SRIDs; computed on SRID 0) | ❌ | ✅ |
| `ST_PointOnSurface` | ❌ | ✅ | ✅ |
| `ST_Centroid` / `ST_Envelope` / `ST_ConvexHull` | geographic SRIDs fail with `not implemented for geographic SRS`; computed on SRID 0 and the SRID restored | ✅ | ✅ |
| `ST_Buffer` | geographic SRIDs: points only, metres | ✅ (degrees) | ✅ (degrees) |
| `ST_SRID(g, srid)` (setter) | ✅ | ❌ (`ST_GeomFromWKB(ST_AsWKB(g), srid)`) | `ST_SetSRID` |
| `ST_Distance_Sphere` | points / multipoints only | points only | `ST_DistanceSphere`, any geometry |
| Ellipsoidal calculations | ✅ geographic SRSs | ❌ | ✅ `geography` |

Unsupported functions throw `UnsupportedSpatialFunctionException` **when the SQL is built**, not when the database runs it. The message names an alternative, for example repairing geometries in Java with JTS `GeometryFixer`. Check first with `SpatialDialect.supports(fn)`.

### 9. SRID handling

| | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| SRID of `ST_GeomFromGeoJSON` | 4326 | **0** | 3.0+: 4326 |
| Operations on different SRIDs | error | silently ignored | error |
| SRID constraint in the column type | `POINT SRID 4326` (required for the spatial index to be used) | not supported | `geometry(Point, 4326)` |

**Handled**: on MariaDB, `GEOM_FROM_GEOJSON` returns SRID 4326, as RFC 7946 and the other databases do.

### 10. Other differences

- `ST_GeometryType` returns:
  - MySQL: `POINT`, with **`GEOMCOLLECTION`** for collections;
  - MariaDB: `POINT`;
  - PostGIS: `ST_Point`.
  - `GEOMETRY_TYPE` returns the upper-case OGC name (`POINT`, `GEOMETRYCOLLECTION`) everywhere: PostGIS uses `GeometryType()`, MySQL uses a `REPLACE`.
- Predicates return 1/0 on MySQL/MariaDB and boolean on PostGIS. Both work in `WHERE` and with JDBC `getBoolean`.
- WKT parsing: MariaDB (10.5 and 11.4) returns NULL for `MULTIPOINT((1 1),(2 2))` and only accepts `MULTIPOINT(1 1,2 2)`. JTS 1.20 `toText()` writes the former. Bind geometries with `sp.geometry(g)` (WKB) instead of passing WKT.
- MySQL accessors such as `ST_Longitude` show floating-point noise (121.49999999999999); `X`/`Y` do not.

### 11. Version notes

- **PostGIS**:
  - 2.2 renamed `ST_Distance_Sphere` to `ST_DistanceSphere`;
  - 3.0 made SRID 4326 the default of `ST_GeomFromGeoJSON`;
  - 3.2 added the srid argument of `ST_Point(x, y, srid)`, so `MAKE_POINT` uses `ST_SetSRID(ST_MakePoint(x, y), srid)` to keep 3.0 working;
  - 3.0.3 has no three-argument `ST_DistanceSphere`.
- **MariaDB** 10.5 and 11.4 have the same functions and the same predicate problems; `ST_Crosses` of polygons is NULL on 11.4 and 1 on 10.5.
- All cases pass on MariaDB 10.5.29 and 11.4.14 and on PostGIS 3.0.3 and 3.4.3.

---

## Design

```
SpatialFunction      database-neutral functions and their meaning (enum, 51 constants in six categories:
      │              constructor, output, accessor, predicate, measurement, processing)
SpatialDialect       one SQL template per function for a database, plus how geometries are bound;
      │ render       built-in MYSQL / MARIADB / POSTGIS, derivable
SpatialExpression    immutable SQL fragment + bound parameters; nests and combines (and/or/not/comparisons/as)
      │
Spatial              the facade: sp.contains(a, b), sp.nearby(...); operands are column names, Geometries or expressions
      │
SpatialWrappers      MyBatis-Plus: where/apply, orderByAsc/Desc, toSql (select list), column(Entity::getX)
```

Design points:

- **Values are always bound parameters**:
  - geometries are encoded by `SpatialDialect.geometry(g)` in the storage format: the internal-format `byte[]` on MySQL/MariaDB, hex EWKB with `CAST(? AS geometry)` on PostGIS;
  - column names are validated as identifiers;
  - custom SQL only enters through `SpatialExpression.sql(template, args...)`.
- **One expression, several renderings**:
  - `getSql()`/`getParams()`: MyBatis-Plus `apply` with `{0}` placeholders;
  - `getJdbcSql()`/`getJdbcParams()`: `?` for JDBC / `JdbcTemplate`;
  - `render(...)`: custom placeholders.
  - An argument a template uses several times (MySQL `CROSSES`) is bound once in the `{n}` form.
- **Fail early**: unsupported functions throw when the SQL is built, with an alternative.
- **Keep the index**: every rewrite keeps an index-usable MBR condition, and `nearby` adds a bounding-box prefilter.
- **The `nearby` box**:
  - computed on a sphere with the smallest radius of curvature of WGS 84 (the meridian radius at the equator, 6335439 m), so it is conservative for both spherical and ellipsoidal distances. A Monte Carlo unit test checks this against Vincenty.
  - left out when it would reach a pole or cross ±180°: the result is the same, only without the index.
- **Only `SpatialWrappers` depends on MyBatis-Plus**; the rest also works with JDBC, `JdbcTemplate` or MyBatis XML.

---

## Functions and the SQL Generated per Database

`{0}`, `{1}`, `{2}` are the arguments; ❌ means unsupported (`UnsupportedSpatialFunctionException`).

**Constructors and output**

| Function (`Spatial` method) | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `GEOM_FROM_TEXT` (`geomFromText`) | `ST_GeomFromText({0}, {1}, 'axis-order=long-lat')` | `ST_GeomFromText({0}, {1})` | `ST_GeomFromText({0}, {1})` |
| `GEOM_FROM_WKB` (`geomFromWkb`) | `ST_GeomFromWKB({0}, {1}, 'axis-order=long-lat')` | `ST_GeomFromWKB({0}, {1})` | `ST_GeomFromWKB({0}, {1})` |
| `GEOM_FROM_GEOJSON` (`geomFromGeoJson`) | `ST_GeomFromGeoJSON({0})` | `ST_GeomFromWKB(ST_AsWKB(ST_GeomFromGeoJSON({0})), 4326)` | `ST_GeomFromGeoJSON({0})` |
| `MAKE_POINT` (`makePoint`) | `ST_SRID(Point({0}, {1}), {2})` | `ST_GeomFromWKB(ST_AsWKB(Point({0}, {1})), {2})` | `ST_SetSRID(ST_MakePoint({0}, {1}), {2})` |
| `SET_SRID` (`setSrid`) | `ST_SRID({0}, {1})` | `ST_GeomFromWKB(ST_AsWKB({0}), {1})` | `ST_SetSRID({0}, {1})` |
| `TRANSFORM` (`transform`) | `ST_Transform({0}, {1})` | ❌ | `ST_Transform({0}, {1})` |
| `AS_TEXT` (`asText`) | `ST_AsText({0}, 'axis-order=long-lat')` | `ST_AsText({0})` | `ST_AsText({0})` |
| `AS_BINARY` (`asBinary`) | `ST_AsBinary({0}, 'axis-order=long-lat')` | `ST_AsBinary({0})` | `ST_AsBinary({0})` |
| `AS_GEOJSON` (`asGeoJson`) | `ST_AsGeoJSON({0}, {1})` | same | same |

**Accessors**

| Function | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `SRID` | `ST_SRID({0})` | same | same |
| `X` / `Y` | `ST_X(ST_SRID({0}, 0))` | `ST_X({0})` | `ST_X({0})` |
| `GEOMETRY_TYPE` | `REPLACE(ST_GeometryType({0}), 'GEOMCOLLECTION', 'GEOMETRYCOLLECTION')` | `ST_GeometryType({0})` | `GeometryType({0})` |
| `IS_EMPTY` / `DIMENSION` | `ST_IsEmpty` / `ST_Dimension` | same | same |
| `IS_VALID` | `ST_IsValid({0})` | ❌ | `ST_IsValid({0})` |

**Predicates**

| Function | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `EQUALS` / `DISJOINT` / `INTERSECTS` | native `ST_*` | native | native |
| `TOUCHES` | `(MBRIntersects AND COALESCE(ST_Touches, …))` | native | native |
| `CROSSES` | `(MBRIntersects AND COALESCE(ST_Crosses(a,b), ST_Crosses(b,a), …))` | `(MBRIntersects AND CASE by dimension ST_Relate … END)` | native |
| `WITHIN` / `CONTAINS` | native | `(MBRIntersects AND ST_Relate(…, 'T*F**F***' / 'T*****FF*'))` | native |
| `OVERLAPS` | `(MBRIntersects AND COALESCE(ST_Overlaps, …))` | `(MBRIntersects AND CASE by dimension … END)` | native |
| `COVERS` / `COVERED_BY` | ❌ | `(MBRIntersects AND one of 4 ST_Relate patterns)` | `ST_Covers` / `ST_CoveredBy` |
| `RELATE` | ❌ | `ST_Relate({0}, {1}, {2})` (no 0/1/2 in the pattern) | `ST_Relate({0}, {1}, {2})` |
| `MBR_INTERSECTS` | `MBRIntersects` | `MBRIntersects` | `&&` |
| `MBR_CONTAINS` / `MBR_WITHIN` | `MBRCovers` / `MBRCoveredBy` | `MBRContains(a,b)` / `MBRContains(b,a)` | `~` / `@` |
| `DWITHIN` | `(ST_Distance({0}, {1}) <= {2})` | same | `ST_DWithin({0}, {1}, {2})` |
| `DWITHIN_SPHERE` | `(ST_Distance_Sphere({0}, {1}, 6371008.7714) <= {2})` | same | `ST_DWithin(CAST(… AS geography), …, {2}, false)` |
| `DWITHIN_SPHEROID` | `(ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326)) <= {2})` | ❌ | `ST_DWithin(CAST(… AS geography), …, {2})` |

The composite `nearby(geometry, center, metres)` and `nearbySpheroid(...)` add the bounding-box prefilter to the exact distance test.

**Measurement**

| Function | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `DISTANCE` / `AREA` / `LENGTH` | native (geographic SRIDs: m, m²) | native (degrees) | native (`geometry`: degrees) |
| `DISTANCE_SPHERE` | `ST_Distance_Sphere({0}, {1}, 6371008.7714)` | same | `ST_DistanceSphere({0}, {1})` |
| `DISTANCE_SPHEROID` | `ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326))` | ❌ | `ST_Distance(CAST({0} AS geography), CAST({1} AS geography))` |
| `AREA_SPHEROID` / `LENGTH_SPHEROID` | `ST_Area/ST_Length(ST_SRID({0}, 4326))` | ❌ | `ST_Area/ST_Length(CAST({0} AS geography))` |

**Processing**

| Function | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `BUFFER` | `ST_Buffer` (geographic SRIDs: points only, metres) | `ST_Buffer` | `ST_Buffer` |
| `CENTROID` / `ENVELOPE` / `CONVEX_HULL` | `ST_SRID(ST_Xxx(ST_SRID({0}, 0)), ST_SRID({0}))` | native | native |
| `SIMPLIFY` | `ST_SRID(ST_Simplify(ST_SRID({0}, 0), {1}), ST_SRID({0}))` | ❌ | `ST_Simplify` |
| `POINT_ON_SURFACE` | ❌ | `ST_PointOnSurface` | `ST_PointOnSurface` |
| `MAKE_VALID` | ❌ | ❌ | `ST_MakeValid` |
| `INTERSECTION` / `UNION` / `DIFFERENCE` / `SYM_DIFFERENCE` | native | native | native |

`SpatialDialect.getTemplate(fn)` returns the complete template.

---

## MyBatis-Plus Integration

```java
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.*;

Spatial sp = Spatial.get();

// 1. conditions: where(...) for func/and/or/not, apply(wrapper, ...) directly
wrapper.func(where(sp.contains(column(Region::getBoundary), point)));
SpatialWrappers.apply(queryWrapper, sp.intersects("boundary", polygon));

// 2. ordering: merged with the wrapper's own orderBy calls in call order
wrapper.func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), center)));

// 3. computed columns in the select list
QueryWrapper<Warehouse> q = new QueryWrapper<>();
q.select("id", "name", SpatialWrappers.toSql(q, sp.distanceSphere("location", center).as("distance")));
List<Map<String, Object>> rows = warehouseMapper.selectMaps(q);

// 4. updates
warehouseMapper.update(null, Wrappers.<Warehouse>lambdaUpdate()
    .set(Warehouse::getStatus, 0)
    .func(where(sp.within(column(Warehouse::getLocation), forbiddenZone))));

// 5. combination, negation, comparison
sp.intersects("a", g).and(sp.distanceSphere("a", center).lt(1000)).not();
```

- `column(Entity::getField)` resolves the column from MyBatis-Plus table metadata, including `@TableField("geo_location")`.
- Parameters are bound through the wrapper's `paramNameValuePairs`, so this works with `QueryWrapper`, `LambdaQueryWrapper`, `UpdateWrapper` and nested conditions.

Without MyBatis-Plus:

```java
SpatialExpression where = sp.nearby("location", center, 5_000);
jdbcTemplate.query("SELECT id FROM warehouse WHERE " + where.getJdbcSql(),
    rowMapper, where.getJdbcParams().toArray());
```

Hand-written mapper SQL: render MyBatis placeholders, insert the SQL with `${}` and bind the parameter array as `#{params[i]}`:

```java
@Select("SELECT * FROM warehouse WHERE ${where}")
List<Warehouse> selectWhere(@Param("where") String where, @Param("params") Object[] params);

SpatialExpression e = sp.nearby("location", center, 5_000);
mapper.selectWhere(e.render(i -> "#{params[" + i + "]}"), e.getParams());
```

---

## Spring Boot Configuration

```yaml
mybatis:
  geometry:
    # MYSQL / MARIADB / POSTGIS; detected when not set
    spatial-dialect: MARIADB
```

Without the property, the dialect is chosen in this order:

1. `spatial-dialect` is set → that dialect; no connection is opened.
2. The storage strategy is PostgreSQL (`database-type: POSTGRESQL` or your own strategy bean) → `POSTGIS`.
3. Exactly one `DataSource` → detected from the connection metadata. MariaDB is recognised by its product name or its version string: MySQL Connector/J reports e.g. `5.5.5-10.11.6-MariaDB`. This uses the same connection as the storage type detection.
4. Otherwise → `MYSQL`, with a log message.

The auto-configuration registers `SpatialDialect` and `Spatial` beans, both `@ConditionalOnMissingBean`, and publishes the dialect as the process-wide default (`SpatialDialect.getDefault()`, `Spatial.get()`). With several data sources of different types, use one `Spatial.of(SpatialDialect.POSTGIS)` style instance per data source.

---

## Custom Dialects

Databases compatible with PostGIS or MySQL (Kingbase, openGauss, PolarDB, OceanBase, …) can start from a built-in dialect:

```java
@Bean
public SpatialDialect spatialDialect() {
    return SpatialDialect.POSTGIS.toBuilder()
        .name("openGauss")
        .function(SpatialFunction.MAKE_VALID, "ST_MakeValid({0})")
        .unsupported(SpatialFunction.TRANSFORM, "proj is not installed; transform coordinates in Java")
        .build();
}
```

The builder validates templates: a template cannot reference more arguments than the function has, and the parameter template may only reference `{0}`. A literal `{0}` in SQL text is a placeholder, as in MyBatis-Plus.

---

## Limitations

- **MySQL spatial indexes** are used only for columns with an SRID attribute (`POINT NOT NULL SRID 4326`) and conditions such as `MBRIntersects(col, constant)` or `ST_Contains(col, constant)`. `DWITHIN_SPHERE` alone cannot use one, so use `nearby`.
- **MySQL ellipsoidal distances** are approximations (see [4](#4-ellipsoidal-accuracy)). For centimetre accuracy or nearly antipodal points, use PostGIS or compute in Java.
- **MariaDB has no ellipsoidal calculations**: the `_SPHEROID` functions are unavailable. Spherical results are within about 0.5% of the ellipsoid.
- **Edges**: geodesics for MySQL geographic SRIDs, straight lines elsewhere (see [7](#7-what-an-edge-is-planar-segment-vs-geodesic)).
- **`DISTANCE_SPHERE`** accepts points only on MySQL/MariaDB (MySQL also accepts multipoints).
- **`nearby`**:
  - expects a longitude/latitude centre;
  - adds no box across a pole or ±180°: the results stay correct, without the index.
- **The built-in dialects** target the oldest supported versions (MySQL 8.0, MariaDB 10.5, PostGIS 3.0) and use no newer functions.

---

## Testing

- Unit tests (`./gradlew test`, no database) cover:
  - rendering of every function in every dialect, and parameter renumbering;
  - dialect detection and builder validation;
  - a Monte Carlo check of the `nearby` box;
  - the SQL generated in MyBatis-Plus wrappers;
  - the Spring Boot auto-configuration.
- Database tests (`@Tag("database")`) take JDBC URLs from environment variables; databases that are not configured are skipped:

```bash
docker run -d --name geo-mysql -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=geo -p 13306:3306 mysql:8.0
docker run -d --name geo-mariadb -e MARIADB_ROOT_PASSWORD=root -e MARIADB_DATABASE=geo -p 13307:3306 mariadb:11.4
docker run -d --name geo-postgis -e POSTGRES_PASSWORD=root -e POSTGRES_DB=geo -p 15432:5432 postgis/postgis:16-3.4

GEOMETRY_IT_MYSQL_URL='jdbc:mysql://localhost:13306/geo?user=root&password=root' \
GEOMETRY_IT_MARIADB_URL='jdbc:mariadb://localhost:13307/geo?user=root&password=root' \
GEOMETRY_IT_POSTGIS_URL='jdbc:postgresql://localhost:15432/geo?user=postgres&password=root' \
./gradlew databaseTest
```

The CI workflow (`database-test` job) runs them against MySQL 8.0, MariaDB 11.4 and PostGIS 16-3.4.

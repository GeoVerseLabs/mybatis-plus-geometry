# 空间函数：跨库差异调研与统一封装

[English](SPATIAL_FUNCTIONS.md) | 简体中文

本文档包括两部分：

1. **调研报告**：MySQL、MariaDB、PostgreSQL/PostGIS 空间函数在函数可用性、坐标轴顺序、计算模型、谓词语义、精度等方面的差异。所有结论均在真实数据库上实测验证。
2. **使用说明**：`io.github.geoverselabs.mybatis.geometry.spatial` 包如何把这些差异封装成一套跨库一致的 API，并与 MyBatis-Plus 条件构造器、Spring Boot 自动配置集成。

---

## 目录

- [快速上手](#快速上手)
- [调研环境与方法](#调研环境与方法)
- [差异调研结论](#差异调研结论)
  - [1. 坐标轴顺序（MySQL 8 地理坐标系）](#1-坐标轴顺序mysql-8-地理坐标系)
  - [2. 计算模型与单位](#2-计算模型与单位)
  - [3. 球面距离：默认半径各不相同](#3-球面距离默认半径各不相同)
  - [4. 椭球计算精度](#4-椭球计算精度)
  - [5. 拓扑谓词的语义错误与 NULL](#5-拓扑谓词的语义错误与-null)
  - [6. MBR（外包矩形）谓词的边界语义](#6-mbr外包矩形谓词的边界语义)
  - [7. 边的几何含义：平面直线 vs 测地线](#7-边的几何含义平面直线-vs-测地线)
  - [8. 函数可用性](#8-函数可用性)
  - [9. SRID 处理](#9-srid-处理)
  - [10. 其他差异](#10-其他差异)
  - [11. 版本差异](#11-版本差异)
- [封装设计](#封装设计)
- [函数一览与各库生成的 SQL](#函数一览与各库生成的-sql)
- [MyBatis-Plus 集成](#mybatis-plus-集成)
- [Spring Boot 配置](#spring-boot-配置)
- [自定义方言](#自定义方言)
- [限制与注意事项](#限制与注意事项)
- [测试](#测试)

---

## 快速上手

```java
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.*;

@Autowired Spatial sp;            // 或 Spatial.get()：使用当前默认方言

Point center = GeometryFactoryProvider.getFactory().createPoint(new Coordinate(121.4737, 31.2304));

// 5 公里内的仓库，由近到远：MySQL、MariaDB、PostGIS 上写法相同、结果相同
List<Warehouse> list = warehouseMapper.selectList(Wrappers.<Warehouse>lambdaQuery()
    .eq(Warehouse::getStatus, 1)
    .func(where(sp.nearby(column(Warehouse::getLocation), center, 5_000)))
    .func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), center))));
```

生成的 SQL（参数都是绑定变量，几何对象按各库存储格式编码）：

| 数据库 | WHERE 条件 |
|---|---|
| MySQL | `(MBRIntersects(location, ?) AND (ST_Distance_Sphere(location, ?, 6371008.7714) <= ?))` |
| MariaDB | 同 MySQL |
| PostGIS | `((location && CAST(? AS geometry)) AND ST_DWithin(CAST(location AS geography), CAST(CAST(? AS geometry) AS geography), ?, false))` |

`nearby` 先用一个保守的经纬度外包框做 `MBRIntersects`/`&&` 过滤，这一步可以走空间索引；再做精确的球面距离判断。

---

## 调研环境与方法

| 数据库 | 版本 |
|---|---|
| MySQL | 8.0.46 |
| MariaDB | 11.4.14、10.5.29 |
| PostgreSQL + PostGIS | 16.4 + 3.4.3、12.5 + 3.0.3 |

方法：

- 每个函数都在各库上用 SQL 实际执行，对照官方语义与参考实现：
  - 拓扑谓词以 JTS（与 GEOS/PostGIS 同源的 DE-9IM 实现）为基准；
  - 球面距离以 haversine 公式为基准；
  - 椭球距离以 Vincenty 公式为基准（与 PostGIS geography 所用的 GeographicLib 相差小于 1e-9）。
- 这些对照固化为测试 `SpatialFunctionDatabaseTest`、`SpatialMybatisPlusDatabaseTest`（见 [测试](#测试)），CI 中在三种数据库上运行。
- 文中数字都是实测值。

---

## 差异调研结论

### 1. 坐标轴顺序（MySQL 8 地理坐标系）

MySQL 8 遵循 EPSG 定义：SRID 4326 的轴顺序是 **纬度在前**。MariaDB 和 PostGIS 始终是 x = 经度。

| 操作（SRID 4326） | MySQL 8 | MariaDB | PostGIS |
|---|---|---|---|
| `ST_GeomFromText('POINT(121.5 31.2)', 4326)` | ❌ 报错 `Latitude 121.5 out of range` | ✅ | ✅ |
| `ST_AsText(g)` | `POINT(31.2 121.5)` | `POINT(121.5 31.2)` | `POINT(121.5 31.2)` |
| `ST_X(g)` | 31.2（纬度） | 121.5 | 121.5 |
| `ST_AsGeoJSON` / `ST_GeomFromGeoJSON` | 经度在前 | 经度在前 | 经度在前 |
| 内部存储格式、`ST_SRID(Point(x, y), 4326)` | 经度在前 | 经度在前 | – |

**封装处理（MySQL）**：
- WKT/WKB 的输入输出都加 `'axis-order=long-lat'` 参数。该参数对 SRID 0、3857 无影响。
- `X`/`Y` 写成 `ST_X(ST_SRID(g, 0))`：先把 SRID 改标为 0，坐标按存储顺序读出。
- `MAKE_POINT` 写成 `ST_SRID(Point(x, y), srid)`。

这样在所有库上都有 x = 经度、y = 纬度。几何参数按 MySQL 内部格式（4 字节 SRID + WKB）绑定，本身就是经度在前，不受影响。

### 2. 计算模型与单位

| | MySQL 8（地理 SRID） | MySQL 8（SRID 0 / 投影） | MariaDB | PostGIS `geometry` | PostGIS `geography` |
|---|---|---|---|---|---|
| 计算模型 | 椭球面 | 平面 | **始终平面** | 平面 | 椭球（默认）/ 球 |
| `ST_Distance` 的单位（4326） | 米 | 坐标单位 | 度 | 度 | 米 |
| `ST_Area` 1°×1° 方框 | 10533592108.96 m² | 1 | 1 | 1 | 10533592046.03 m² |
| 不同 SRID 混用 | 报错 | 报错 | **静默忽略** | 报错 | – |

同一句 `ST_Distance(a, b)`，在 MySQL 返回米，在 MariaDB/PostGIS 返回度。封装为此区分了三类函数：

- **不带后缀**（`DISTANCE`、`AREA`、`LENGTH`、`DWITHIN`、`BUFFER`）：各库原生语义，单位随库和 SRID 而定。
- **`_SPHERE`**：所有库都返回球面上的米，半径统一为 6371008.7714 m（WGS 84 平均半径）。
- **`_SPHEROID`**：WGS 84 椭球上的米。MySQL 用地理 SRS 计算，PostGIS 转成 `geography` 计算；MariaDB 不支持，见 [8](#8-函数可用性)。

### 3. 球面距离：默认半径各不相同

(121.5, 31.5) → (121.6, 31.6) 的球面距离：

| 写法 | 结果（米） | 使用的半径 |
|---|---|---|
| MySQL `ST_Distance_Sphere`，SRID 4326 | 14609.4294015 | 椭球平均半径 ≈ 6371008.77 |
| MySQL `ST_Distance_Sphere`，SRID 0 | 14609.3771841 | 6370986 |
| MariaDB `ST_Distance_Sphere` | 14609.3771841 | 6370986 |
| PostGIS `ST_DistanceSphere` | 14609.4294015 | 由 SRID 的椭球推得（4326：6371008.77） |
| PostGIS `geography`，`use_spheroid = false` | 14609.4294015 | 平均半径 |

两者差 5 cm，绝对值不大，但 `DWITHIN_SPHERE` 在边界附近会给出不同结果。

**封装处理**：MySQL/MariaDB 显式传入半径 6371008.7714；PostGIS 用 `geography` 的球面模式。实测三库与 haversine 的结果一致到 1e-3 m 以内。

另外，PostGIS 2.2 起把 `ST_Distance_Sphere` 更名为 `ST_DistanceSphere`，旧名已删除；`ST_DistanceSphere` 的第三个参数（半径）在 PostGIS 3.0 中不存在。

### 4. 椭球计算精度

| 起点 → 终点 | MySQL `ST_Distance`（4326） | PostGIS `geography` | 差值 | 相对误差 |
|---|---|---|---|---|
| (121.5 31.5) → (121.6 31.6) | 14597.9408 | 14597.9349 | +6 mm | 4.1e-7 |
| 上海 → 北京 | 1066681.350 | 1066676.401 | +4.95 m | 4.6e-6 |
| (0 0) → (10 10) | 1565092.277 | 1565109.099 | −16.8 m | 1.1e-5 |
| 纽约 → 巴黎 | 5853483.475 | 5853490.433 | −6.96 m | 1.2e-6 |
| (0 0) → (170 10) | 18455363.47 | 18455109.24 | +254 m | 1.4e-5 |
| (0 0) → (179 0.5)（接近对跖点） | 19906498.5 | 19902751.0 | **+3.7 km** | 1.9e-4 |

- PostGIS `geography` 使用 GeographicLib，与 Vincenty 公式相差小于 1e-9，可视为精确值。
- MySQL 的椭球距离是近似算法，误差特征与 Andoyer–Lambert 类公式一致：常规距离的相对误差在 1e-6 ~ 2e-5，接近对跖点时迅速变大。
- MySQL 的面积、长度与 PostGIS 吻合得很好：1°×1° 方框面积相对误差 6e-9；`LINESTRING(121 31, 122 32)` 长度 146009.804 vs 146009.748，相对误差 3.8e-7。

### 5. 拓扑谓词的语义错误与 NULL

用 26 组精确可表示的几何对，正反两个参数顺序都测，与 JTS 的 DE-9IM 结果逐一比较（`predicatesFollowTheDe9imDefinitions`）。

**MariaDB（10.5 与 11.4 均如此）**：

| 谓词 | 用例 | MariaDB | 正确结果 |
|---|---|---|---|
| `ST_Contains` / `ST_Within` | 多边形与其**边上**的点 | 1 | 0（只接触边界不算包含） |
| `ST_Contains` | 多边形与沿边的线段 | 1 | 0 |
| `ST_Overlaps` | 相邻（共边）的两个方框 | 1 | 0 |
| `ST_Overlaps` | 交叉成 X 的两条线 | 1 | 0（应为 Crosses） |
| `ST_Crosses` | 多边形与多边形 | 11.4：NULL；10.5：1 | 0 |
| `ST_Crosses` | 共线重叠的两条线 | 1 | 0 |
| `ST_Relate(a, b, '0********')` | 维度字符 0/1/2 | **按 T 处理** | 按维度判断 |

只用 T/F/* 的 `ST_Relate` 模式在 MariaDB 上是正确的。

**MySQL 8**：凡是 OGC 定义为 false 的情况，`ST_Crosses`、`ST_Overlaps`、`ST_Touches` 都返回 **NULL**：
- `ST_Crosses` 第一个参数是面或第二个参数是点；
- `ST_Overlaps` 两参数维度不同；
- `ST_Touches` 两个点；
- 任一参数为空几何。

在 `WHERE` 中 NULL 等同于 false，但取反时结果不同：`NOT ST_Crosses(...)` 会丢掉这些行。此外，面穿过线时 `ST_Crosses(面, 线)` 应为 1（OGC 定义对称），MySQL 却返回 NULL。

**封装处理**：

- **MariaDB**：
  - `CONTAINS`、`WITHIN`、`COVERS`、`COVERED_BY` 改用 DE-9IM 模式，通过 `ST_Relate` 计算。
  - `CROSSES`、`OVERLAPS` 按两参数维度选择模式。
  - 线/线情形需要内部交集的维度，由于 MariaDB 不识别维度字符，改用 `ST_Dimension(ST_Intersection(a, b))` 求得。线的边界只是端点，所以交集里的线段必然在两者内部。
  - `relate()` 传入含 0/1/2 的模式时，直接抛 `UnsupportedSpatialFunctionException`，而不是返回错误结果。
- **MySQL**：
  - 用 `COALESCE(...)` 把上述 NULL 变成 0。
  - `CROSSES` 交换参数再算一次，利用其对称性。
  - 参数本身为 NULL 时仍返回 NULL，与原生函数一致。
- **两库都适用**：改写后的谓词前面加一个 `MBRIntersects(a, b) AND`。这是原谓词的必要条件，能让优化器继续使用空间索引。实测 `EXPLAIN`：单独的 `COALESCE(...)` 或 `ST_Relate(...)` 是全表扫描（`type=ALL`），加上前缀后恢复为 `type=range`。

改写后 MySQL、MariaDB 10.5/11.4、PostGIS 3.0/3.4 在全部用例上都与 JTS 一致。

### 6. MBR（外包矩形）谓词的边界语义

外包框 `(0 0, 2 2)` 与其边上的点 `POINT(0 1)`：

| | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| contains（框 ⊇ 点） | `MBRContains` = 0 | `MBRContains` = 1 | `~` = 1 |
| within（点 ⊆ 框） | `MBRWithin` = 0 | `MBRWithin` = **0** | `@` = 1 |
| 含边界的 contains/within | `MBRCovers` / `MBRCoveredBy` = 1 | 无 | – |

MariaDB 的 `MBRContains` 包含边界，`MBRWithin` 却不包含，两者互相矛盾。

**封装处理**：`MBR_CONTAINS`、`MBR_WITHIN` 统一为**包含边界**的语义（与 PostGIS 一致，适合作为预过滤）：
- MySQL 用 `MBRCovers` / `MBRCoveredBy`；
- MariaDB 用 `MBRContains(a, b)` / `MBRContains(b, a)`。

### 7. 边的几何含义：平面直线 vs 测地线

MySQL 对地理 SRID 把多边形的边当作**测地线**（与 PostGIS `geography` 相同）；PostGIS `geometry` 和 MariaDB 把边当作**经纬度平面上的直线**。测地线在纬线方向的边会向极地方向弯出去。以方框 `POLYGON((121 31, 122 31, 122 32, 121 32, 121 31))` 为例：

| 点 | MySQL 4326 `ST_Contains` | PostGIS `geometry` | PostGIS `geography` 相交 |
|---|---|---|---|
| (121.5, 31.0005) | 0 | 1 | 0 |
| (121.5, 32.0005) | 1 | 0 | 1 |
| (121.5, 31.5) | 1 | 1 | 1 |

1° 长的边，两种解释最多相差约 0.001°（约 100 m）。经线方向的边本身就是测地线，没有差别。

封装**保留各库原生的边语义**：把 MySQL 改成平面语义需要在列上套 `ST_SRID(col, 0)`，这会让空间索引失效。需要严格一致的结果时，可以：
- 在 MySQL 上自行用 `setSrid(column, 0)` 包一层（代价是不走索引）；
- 或者让多边形的边足够短，使两种解释的差别可以忽略。

### 8. 函数可用性

| 函数 | MySQL 8.0 | MariaDB 10.5–11.4 | PostGIS 3.x |
|---|---|---|---|
| `ST_Covers` / `ST_CoveredBy` | ❌ | ❌（封装用 `ST_Relate` 模拟） | ✅ |
| `ST_Relate(a, b, pattern)` | ❌ | ⚠️ 维度字符按 T 处理 | ✅ |
| `ST_DWithin` | ❌（封装用 `ST_Distance <=`） | ❌（同左） | ✅ |
| `ST_Transform` | ✅（如 4326→3857；4490 等缺少 TOWGS84 参数的坐标系会报错） | ❌ | ✅ |
| `ST_IsValid` | ✅ | ❌ | ✅ |
| `ST_MakeValid` | ❌ | ❌ | ✅ |
| `ST_Simplify` | ✅（地理 SRID 报错，封装用 SRID 0 计算） | ❌ | ✅ |
| `ST_PointOnSurface` | ❌ | ✅ | ✅ |
| `ST_Centroid` / `ST_Envelope` / `ST_ConvexHull` | 地理 SRID 报错 `not implemented for geographic SRS`，封装用 SRID 0 计算后还原 SRID | ✅ | ✅ |
| `ST_Buffer` | 地理 SRID 只支持点（单位米） | ✅（度） | ✅（度） |
| `ST_SRID(g, srid)`（设置 SRID） | ✅ | ❌（封装用 `ST_GeomFromWKB(ST_AsWKB(g), srid)`） | `ST_SetSRID` |
| `ST_Distance_Sphere` | 只支持点 / 多点 | 只支持点 | `ST_DistanceSphere`，任意几何 |
| 椭球计算 | ✅ 地理 SRS | ❌ | ✅ `geography` |

不支持的函数在**构造 SQL 时**就抛出 `UnsupportedSpatialFunctionException`，异常消息给出替代方案（例如用 JTS 的 `GeometryFixer` 在 Java 中修复），不会等到数据库执行时才报错。可以先用 `SpatialDialect.supports(fn)` 判断。

### 9. SRID 处理

| | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `ST_GeomFromGeoJSON` 的结果 SRID | 4326 | **0** | 3.0+：4326 |
| 不同 SRID 的几何做运算 | 报错 | 静默忽略 | 报错 |
| 列定义时约束 SRID | `POINT SRID 4326`（空间索引要求列有 SRID 属性） | 不支持 | `geometry(Point, 4326)` |

**封装处理**：MariaDB 的 `GEOM_FROM_GEOJSON` 结果统一设为 4326，与 RFC 7946 和其他两库一致。

### 10. 其他差异

- `ST_GeometryType` 的返回值：
  - MySQL：`POINT`，集合类型为 **`GEOMCOLLECTION`**；
  - MariaDB：`POINT`；
  - PostGIS：`ST_Point`。
  - 封装统一为大写 OGC 名称（`POINT`、`GEOMETRYCOLLECTION`）：PostGIS 用 `GeometryType()`，MySQL 用 `REPLACE`。
- 谓词的返回类型：MySQL/MariaDB 返回 1/0，PostGIS 返回 boolean。两者都能直接放在 `WHERE` 里，JDBC `getBoolean` 也都能读取。
- WKT 解析：MariaDB（10.5 与 11.4）不接受 `MULTIPOINT((1 1),(2 2))` 写法，返回 NULL，只接受 `MULTIPOINT(1 1,2 2)`。JTS 1.20 的 `toText()` 输出的正是前一种。建议用 `sp.geometry(g)` 绑定几何参数（WKB 编码），不要拼 WKT。
- MySQL 的 `ST_Longitude` 等存取函数存在浮点噪声（121.49999999999999），封装的 `X`/`Y` 没有这个问题。

### 11. 版本差异

- **PostGIS**：
  - 2.2 起 `ST_Distance_Sphere` 更名为 `ST_DistanceSphere`；
  - 3.0 起 `ST_GeomFromGeoJSON` 默认 SRID 为 4326；
  - 3.2 起 `ST_Point(x, y, srid)` 才支持 srid 参数，所以封装用 `ST_SetSRID(ST_MakePoint(x, y), srid)`，兼容 3.0；
  - 3.0.3 没有三参数的 `ST_DistanceSphere`。
- **MariaDB**：10.5 与 11.4 的函数覆盖和谓词问题相同；11.4 的 `ST_Crosses` 对面返回 NULL，10.5 返回 1。
- 全部用例在 MariaDB 10.5.29、11.4.14 和 PostGIS 3.0.3、3.4.3 上通过。

---

## 封装设计

```
SpatialFunction      与数据库无关的函数及其语义（枚举，51 个；分构造、输出、存取、谓词、度量、处理六类）
      │
SpatialDialect       每个库一套 SQL 模板 + 几何参数的绑定方式；内置 MYSQL / MARIADB / POSTGIS，可派生
      │ render(fn, args)
SpatialExpression    不可变的「SQL 片段 + 绑定参数」，可任意嵌套、组合（and/or/not/比较/as）
      │
Spatial              面向使用者的门面：sp.contains(a, b)、sp.nearby(...)；操作数可以是列名、Geometry 或表达式
      │
SpatialWrappers      接入 MyBatis-Plus：where/apply、orderByAsc/Desc、toSql（select 列表）、column(Entity::getX)
```

设计要点：

- **值永远是绑定参数**：
  - 几何对象由 `SpatialDialect.geometry(g)` 按各库存储格式编码：MySQL/MariaDB 绑定内部格式 `byte[]`，PostGIS 绑定十六进制 EWKB 加 `CAST(? AS geometry)`。
  - 列名经标识符校验，不允许拼入 SQL 表达式。
  - 自定义 SQL 只能通过 `SpatialExpression.sql(template, args...)` 显式写入。
- **一个表达式，多种渲染**：
  - `getSql()`/`getParams()`：MyBatis-Plus `apply` 用的 `{0}` 占位符；
  - `getJdbcSql()`/`getJdbcParams()`：JDBC / `JdbcTemplate` 用的 `?`；
  - `render(...)`：自定义占位符。
  - 模板里重复引用的参数（例如 MySQL 的 `CROSSES`）在 `{n}` 形式下只绑定一次。
- **不支持就早失败**：未实现的函数在构造 SQL 时抛异常，并给出替代方案。
- **不影响索引**：所有改写都保留可用索引的 MBR 条件；`nearby` 自动加外包框预过滤。
- **`nearby` 的外包框**：以 WGS 84 椭球最小曲率半径（赤道子午圈曲率半径 6335439 m）在球面上推算。
  - 对球面距离和椭球距离都偏保守，不会漏掉数据。单元测试用 Monte Carlo 和 Vincenty 公式验证过。
  - 跨越极点或 ±180° 经线时不加外包框：结果不变，只是不走索引。
- **核心不依赖 MyBatis-Plus**：只有 `SpatialWrappers` 依赖 MyBatis-Plus，其他类可以用在 JDBC、`JdbcTemplate`、MyBatis XML 中。

---

## 函数一览与各库生成的 SQL

`{0}`、`{1}`、`{2}` 依次是参数；❌ 表示不支持，调用时抛出 `UnsupportedSpatialFunctionException`。

**构造与输出**

| 函数（`Spatial` 方法） | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `GEOM_FROM_TEXT`（`geomFromText`） | `ST_GeomFromText({0}, {1}, 'axis-order=long-lat')` | `ST_GeomFromText({0}, {1})` | `ST_GeomFromText({0}, {1})` |
| `GEOM_FROM_WKB`（`geomFromWkb`） | `ST_GeomFromWKB({0}, {1}, 'axis-order=long-lat')` | `ST_GeomFromWKB({0}, {1})` | `ST_GeomFromWKB({0}, {1})` |
| `GEOM_FROM_GEOJSON`（`geomFromGeoJson`） | `ST_GeomFromGeoJSON({0})` | `ST_GeomFromWKB(ST_AsWKB(ST_GeomFromGeoJSON({0})), 4326)` | `ST_GeomFromGeoJSON({0})` |
| `MAKE_POINT`（`makePoint`） | `ST_SRID(Point({0}, {1}), {2})` | `ST_GeomFromWKB(ST_AsWKB(Point({0}, {1})), {2})` | `ST_SetSRID(ST_MakePoint({0}, {1}), {2})` |
| `SET_SRID`（`setSrid`） | `ST_SRID({0}, {1})` | `ST_GeomFromWKB(ST_AsWKB({0}), {1})` | `ST_SetSRID({0}, {1})` |
| `TRANSFORM`（`transform`） | `ST_Transform({0}, {1})` | ❌ | `ST_Transform({0}, {1})` |
| `AS_TEXT`（`asText`） | `ST_AsText({0}, 'axis-order=long-lat')` | `ST_AsText({0})` | `ST_AsText({0})` |
| `AS_BINARY`（`asBinary`） | `ST_AsBinary({0}, 'axis-order=long-lat')` | `ST_AsBinary({0})` | `ST_AsBinary({0})` |
| `AS_GEOJSON`（`asGeoJson`） | `ST_AsGeoJSON({0}, {1})` | 同左 | 同左 |

**存取**

| 函数 | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `SRID` | `ST_SRID({0})` | 同左 | 同左 |
| `X` / `Y` | `ST_X(ST_SRID({0}, 0))` | `ST_X({0})` | `ST_X({0})` |
| `GEOMETRY_TYPE` | `REPLACE(ST_GeometryType({0}), 'GEOMCOLLECTION', 'GEOMETRYCOLLECTION')` | `ST_GeometryType({0})` | `GeometryType({0})` |
| `IS_EMPTY` / `DIMENSION` | `ST_IsEmpty` / `ST_Dimension` | 同左 | 同左 |
| `IS_VALID` | `ST_IsValid({0})` | ❌ | `ST_IsValid({0})` |

**谓词**

| 函数 | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `EQUALS` / `DISJOINT` / `INTERSECTS` | 原生 `ST_*` | 原生 | 原生 |
| `TOUCHES` | `(MBRIntersects AND COALESCE(ST_Touches, …))` | 原生 | 原生 |
| `CROSSES` | `(MBRIntersects AND COALESCE(ST_Crosses(a,b), ST_Crosses(b,a), …))` | `(MBRIntersects AND CASE 按维度 ST_Relate … END)` | 原生 |
| `WITHIN` / `CONTAINS` | 原生 | `(MBRIntersects AND ST_Relate(…, 'T*F**F***' / 'T*****FF*'))` | 原生 |
| `OVERLAPS` | `(MBRIntersects AND COALESCE(ST_Overlaps, …))` | `(MBRIntersects AND CASE 按维度 … END)` | 原生 |
| `COVERS` / `COVERED_BY` | ❌ | `(MBRIntersects AND 4 个 ST_Relate 模式之一)` | `ST_Covers` / `ST_CoveredBy` |
| `RELATE` | ❌ | `ST_Relate({0}, {1}, {2})`（模式不能含 0/1/2） | `ST_Relate({0}, {1}, {2})` |
| `MBR_INTERSECTS` | `MBRIntersects` | `MBRIntersects` | `&&` |
| `MBR_CONTAINS` / `MBR_WITHIN` | `MBRCovers` / `MBRCoveredBy` | `MBRContains(a,b)` / `MBRContains(b,a)` | `~` / `@` |
| `DWITHIN` | `(ST_Distance({0}, {1}) <= {2})` | 同左 | `ST_DWithin({0}, {1}, {2})` |
| `DWITHIN_SPHERE` | `(ST_Distance_Sphere({0}, {1}, 6371008.7714) <= {2})` | 同左 | `ST_DWithin(CAST(… AS geography), …, {2}, false)` |
| `DWITHIN_SPHEROID` | `(ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326)) <= {2})` | ❌ | `ST_DWithin(CAST(… AS geography), …, {2})` |

另有组合方法 `nearby(geometry, center, metres)` 和 `nearbySpheroid(...)`，即外包框预过滤加精确距离判断。

**度量**

| 函数 | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `DISTANCE` / `AREA` / `LENGTH` | 原生（地理 SRID：米、平方米） | 原生（度） | 原生（`geometry`：度） |
| `DISTANCE_SPHERE` | `ST_Distance_Sphere({0}, {1}, 6371008.7714)` | 同左 | `ST_DistanceSphere({0}, {1})` |
| `DISTANCE_SPHEROID` | `ST_Distance(ST_SRID({0}, 4326), ST_SRID({1}, 4326))` | ❌ | `ST_Distance(CAST({0} AS geography), CAST({1} AS geography))` |
| `AREA_SPHEROID` / `LENGTH_SPHEROID` | `ST_Area/ST_Length(ST_SRID({0}, 4326))` | ❌ | `ST_Area/ST_Length(CAST({0} AS geography))` |

**处理**

| 函数 | MySQL | MariaDB | PostGIS |
|---|---|---|---|
| `BUFFER` | `ST_Buffer`（地理 SRID：仅点，米） | `ST_Buffer` | `ST_Buffer` |
| `CENTROID` / `ENVELOPE` / `CONVEX_HULL` | `ST_SRID(ST_Xxx(ST_SRID({0}, 0)), ST_SRID({0}))` | 原生 | 原生 |
| `SIMPLIFY` | `ST_SRID(ST_Simplify(ST_SRID({0}, 0), {1}), ST_SRID({0}))` | ❌ | `ST_Simplify` |
| `POINT_ON_SURFACE` | ❌ | `ST_PointOnSurface` | `ST_PointOnSurface` |
| `MAKE_VALID` | ❌ | ❌ | `ST_MakeValid` |
| `INTERSECTION` / `UNION` / `DIFFERENCE` / `SYM_DIFFERENCE` | 原生 | 原生 | 原生 |

完整模板可以用 `SpatialDialect.getTemplate(fn)` 查看。

---

## MyBatis-Plus 集成

```java
import static io.github.geoverselabs.mybatis.geometry.spatial.SpatialWrappers.*;

Spatial sp = Spatial.get();

// 1. 条件：where(...) 用于 func/and/or/not，apply(wrapper, ...) 直接添加
wrapper.func(where(sp.contains(column(Region::getBoundary), point)));
SpatialWrappers.apply(queryWrapper, sp.intersects("boundary", polygon));

// 2. 排序：与 wrapper 自身的 orderBy 按调用顺序合并
wrapper.func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), center)));

// 3. select 列表中的计算列
QueryWrapper<Warehouse> q = new QueryWrapper<>();
q.select("id", "name", SpatialWrappers.toSql(q, sp.distanceSphere("location", center).as("distance")));
List<Map<String, Object>> rows = warehouseMapper.selectMaps(q);

// 4. 更新
warehouseMapper.update(null, Wrappers.<Warehouse>lambdaUpdate()
    .set(Warehouse::getStatus, 0)
    .func(where(sp.within(column(Warehouse::getLocation), forbiddenZone))));

// 5. 组合、取反、比较
sp.intersects("a", g).and(sp.distanceSphere("a", center).lt(1000)).not();
```

- `column(Entity::getField)` 根据 MyBatis-Plus 表元数据解析列名，`@TableField("geo_location")` 也能识别。
- 参数通过 wrapper 的 `paramNameValuePairs` 绑定，适用于 `QueryWrapper`、`LambdaQueryWrapper`、`UpdateWrapper` 和嵌套条件。

不使用 MyBatis-Plus 时：

```java
SpatialExpression where = sp.nearby("location", center, 5_000);
jdbcTemplate.query("SELECT id FROM warehouse WHERE " + where.getJdbcSql(),
    rowMapper, where.getJdbcParams().toArray());
```

手写的 Mapper SQL：用 `render` 生成 MyBatis 占位符，以 `${}` 写入，参数数组以 `#{params[i]}` 绑定：

```java
@Select("SELECT * FROM warehouse WHERE ${where}")
List<Warehouse> selectWhere(@Param("where") String where, @Param("params") Object[] params);

SpatialExpression e = sp.nearby("location", center, 5_000);
mapper.selectWhere(e.render(i -> "#{params[" + i + "]}"), e.getParams());
```

---

## Spring Boot 配置

```yaml
mybatis:
  geometry:
    # MYSQL / MARIADB / POSTGIS；不设置时自动检测
    spatial-dialect: MARIADB
```

不设置时按以下顺序确定方言：

1. 配置了 `spatial-dialect` → 使用配置值，不打开数据库连接。
2. 存储策略是 PostgreSQL（`database-type: POSTGRESQL` 或自定义策略 Bean）→ `POSTGIS`。
3. 只有一个 `DataSource` 时 → 从连接元数据检测。产品名或版本号中含 `MariaDB` 即为 MariaDB：MySQL Connector/J 连接 MariaDB 时，版本号类似 `5.5.5-10.11.6-MariaDB`。这次检测与存储类型检测共用一次连接。
4. 其他情况 → `MYSQL`，并打印提示日志。

自动配置注册的 Bean：`SpatialDialect` 和 `Spatial`，都带 `@ConditionalOnMissingBean`，可以自定义覆盖。最终生效的方言会发布为进程级默认值（`SpatialDialect.getDefault()`、`Spatial.get()`）。多数据源且库类型不同时，每个数据源各自用 `Spatial.of(SpatialDialect.POSTGIS)` 这样的实例。

---

## 自定义方言

兼容 PostGIS 或 MySQL 的数据库（Kingbase、openGauss、PolarDB、OceanBase 等），可以从内置方言派生：

```java
@Bean
public SpatialDialect spatialDialect() {
    return SpatialDialect.POSTGIS.toBuilder()
        .name("openGauss")
        .function(SpatialFunction.MAKE_VALID, "ST_MakeValid({0})")
        .unsupported(SpatialFunction.TRANSFORM, "未安装 proj，请在 Java 中转换坐标")
        .build();
}
```

Builder 会校验模板：引用的参数个数不能超过函数的参数个数，参数模板只能引用 `{0}`。在 SQL 中写字面量的 `{0}` 会被当作占位符，这一点与 MyBatis-Plus 一致。

---

## 限制与注意事项

- **MySQL 的空间索引**：只有在列定义了 SRID 属性（`POINT NOT NULL SRID 4326`）、并且条件是 `MBRIntersects(col, 常量)`、`ST_Contains(col, 常量)` 这类形式时才会使用。`DWITHIN_SPHERE` 本身不走索引，所以请用 `nearby`。
- **MySQL 的椭球距离**是近似值（见 [4](#4-椭球计算精度)），需要厘米级精度或计算接近对跖点的距离时，请用 PostGIS 或在 Java 中计算。
- **MariaDB 没有椭球计算**：`_SPHEROID` 系列不可用。球面结果与椭球相差最多约 0.5%。
- **边的语义**：MySQL 地理 SRID 用测地线，其他库用平面直线，见 [7](#7-边的几何含义平面直线-vs-测地线)。
- **`DISTANCE_SPHERE`**：在 MySQL/MariaDB 上只支持点（MySQL 还支持多点）。
- **`nearby`**：
  - 中心点必须是经纬度坐标；
  - 跨极点或 ±180° 经线时不加外包框预过滤，结果仍然正确，但不走索引。
- **内置方言**按最低支持版本（MySQL 8.0、MariaDB 10.5、PostGIS 3.0）编写，不使用更新版本才有的函数。

---

## 测试

- 单元测试（`./gradlew test`，不需要数据库）覆盖：
  - 每个方言每个函数的渲染、参数重编号；
  - 方言检测、Builder 校验；
  - `nearby` 外包框的 Monte Carlo 验证；
  - MyBatis-Plus wrapper 生成的 SQL；
  - Spring Boot 自动配置。
- 数据库测试（`@Tag("database")`）通过环境变量指定 JDBC URL；未设置的库会跳过：

```bash
docker run -d --name geo-mysql -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=geo -p 13306:3306 mysql:8.0
docker run -d --name geo-mariadb -e MARIADB_ROOT_PASSWORD=root -e MARIADB_DATABASE=geo -p 13307:3306 mariadb:11.4
docker run -d --name geo-postgis -e POSTGRES_PASSWORD=root -e POSTGRES_DB=geo -p 15432:5432 postgis/postgis:16-3.4

GEOMETRY_IT_MYSQL_URL='jdbc:mysql://localhost:13306/geo?user=root&password=root' \
GEOMETRY_IT_MARIADB_URL='jdbc:mariadb://localhost:13307/geo?user=root&password=root' \
GEOMETRY_IT_POSTGIS_URL='jdbc:postgresql://localhost:15432/geo?user=postgres&password=root' \
./gradlew databaseTest
```

CI 工作流（`database-test` 任务）在 MySQL 8.0、MariaDB 11.4、PostGIS 16-3.4 上运行这些测试。

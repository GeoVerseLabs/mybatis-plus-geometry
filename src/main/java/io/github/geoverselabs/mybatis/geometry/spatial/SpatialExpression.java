package io.github.geoverselabs.mybatis.geometry.spatial;

import org.locationtech.jts.geom.Geometry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/**
 * An immutable SQL expression together with the values bound to its parameters.
 *
 * <p>Expressions are produced by {@link Spatial} and {@link SpatialDialect} and can be nested as
 * arguments of other expressions. Values are never concatenated into the SQL text; each parameter is
 * a placeholder that the caller renders for its environment:</p>
 * <ul>
 *   <li>MyBatis-Plus wrappers: {@link #getSql()} uses the {@code {0}}, {@code {1}} placeholders of
 *       {@code wrapper.apply(sql, params)} together with {@link #getParams()}; see also
 *       {@code SpatialWrappers}</li>
 *   <li>JDBC and {@code JdbcTemplate}: {@link #getJdbcSql()} with {@link #getJdbcParams()}</li>
 *   <li>anything else: {@link #render(IntFunction)}</li>
 * </ul>
 *
 * <p>A parameter used several times in the SQL (some dialects repeat an argument) has a single
 * index in {@link #getSql()}; {@link #getJdbcParams()} repeats its value for every {@code ?}.</p>
 */
public final class SpatialExpression {

    /** An unquoted, backtick-, double-quote- or bracket-quoted identifier. */
    private static final String IDENTIFIER_PART =
        "(?:[\\p{L}_][\\p{L}\\p{N}_$]*|`(?:[^`]|``)+`|\"(?:[^\"]|\"\")+\"|\\[[^\\]]+\\])";

    /** A column, optionally qualified with up to three prefixes (schema, table, alias). */
    private static final Pattern COLUMN = Pattern.compile(IDENTIFIER_PART + "(?:\\." + IDENTIFIER_PART + "){0,3}");

    private static final Pattern ALIAS = Pattern.compile(IDENTIFIER_PART);

    /** SQL text ({@code String}) and parameter references ({@code Integer} index into {@link #params}). */
    private final List<Object> parts;

    private final List<Object> params;

    SpatialExpression(List<Object> parts, List<Object> params) {
        this.parts = Collections.unmodifiableList(parts);
        this.params = Collections.unmodifiableList(params);
    }

    // ==================== Factories ====================

    /**
     * A column reference, such as {@code location}, {@code w.location} or {@code `location`}.
     *
     * @param name the column name, optionally qualified and quoted
     * @return the expression
     * @throws IllegalArgumentException if the name is not a plain or quoted identifier; use
     *                                  {@link #sql(String, SpatialExpression...)} for other SQL
     */
    public static SpatialExpression column(String name) {
        if (name == null || !COLUMN.matcher(name).matches()) {
            throw new IllegalArgumentException("Not a column name: '" + name
                + "'. Use SpatialExpression.sql(...) for SQL expressions.");
        }
        List<Object> parts = new ArrayList<>(1);
        parts.add(name);
        return new SpatialExpression(parts, new ArrayList<>(0));
    }

    /**
     * A bound parameter holding a plain value (number, string, {@code byte[]}, ...).
     * Geometries are bound with {@link Spatial#geometry(Geometry)}, which encodes them for the database.
     *
     * @param value the value
     * @return the expression
     * @throws IllegalArgumentException for null, NaN and infinite numbers, and geometries
     */
    public static SpatialExpression value(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("Parameter value must not be null; use sql(\"NULL\") for SQL NULL");
        }
        if (value instanceof Geometry) {
            throw new IllegalArgumentException("Bind geometries with Spatial.geometry(geometry), which encodes them "
                + "for the database");
        }
        if ((value instanceof Double d && !Double.isFinite(d)) || (value instanceof Float f && !Float.isFinite(f))) {
            throw new IllegalArgumentException("Parameter value must be finite: " + value);
        }
        List<Object> parts = new ArrayList<>(1);
        parts.add(0);
        List<Object> params = new ArrayList<>(1);
        params.add(value);
        return new SpatialExpression(parts, params);
    }

    /**
     * An SQL expression built from a template whose {@code {0}}, {@code {1}}, ... references are
     * replaced by the given expressions, for SQL that {@link Spatial} does not cover:
     *
     * <pre>{@code
     * SpatialExpression.sql("ST_Buffer(CAST({0} AS geography), {1})", column("location"), value(500))
     * }</pre>
     *
     * <p>The template text is used verbatim: never build it from untrusted input. Pass values as
     * arguments instead.</p>
     *
     * @param template the SQL template
     * @param args     the expressions referenced by the template
     * @return the expression
     * @throws IllegalArgumentException if the template references a missing argument
     */
    public static SpatialExpression sql(String template, SpatialExpression... args) {
        return SqlTemplate.parse(template).apply(args == null ? new SpatialExpression[0] : args);
    }

    // ==================== Composition ====================

    /**
     * {@code (this AND other)}.
     *
     * @param other the other condition
     * @return the combined condition
     */
    public SpatialExpression and(SpatialExpression other) {
        return sql("({0} AND {1})", this, Objects.requireNonNull(other, "other"));
    }

    /**
     * {@code (this OR other)}.
     *
     * @param other the other condition
     * @return the combined condition
     */
    public SpatialExpression or(SpatialExpression other) {
        return sql("({0} OR {1})", this, Objects.requireNonNull(other, "other"));
    }

    /**
     * {@code (NOT this)}.
     *
     * @return the negated condition
     */
    public SpatialExpression not() {
        return sql("(NOT {0})", this);
    }

    /**
     * {@code (this > value)}.
     *
     * @param value a number, another value or an expression
     * @return the condition
     */
    public SpatialExpression gt(Object value) {
        return compare(">", value);
    }

    /**
     * {@code (this >= value)}.
     *
     * @param value a number, another value or an expression
     * @return the condition
     */
    public SpatialExpression ge(Object value) {
        return compare(">=", value);
    }

    /**
     * {@code (this < value)}.
     *
     * @param value a number, another value or an expression
     * @return the condition
     */
    public SpatialExpression lt(Object value) {
        return compare("<", value);
    }

    /**
     * {@code (this <= value)}.
     *
     * @param value a number, another value or an expression
     * @return the condition
     */
    public SpatialExpression le(Object value) {
        return compare("<=", value);
    }

    /**
     * {@code (this = value)}.
     *
     * @param value a number, another value or an expression
     * @return the condition
     */
    public SpatialExpression eq(Object value) {
        return compare("=", value);
    }

    private SpatialExpression compare(String operator, Object value) {
        SpatialExpression right = value instanceof SpatialExpression e ? e : value(value);
        return sql("({0} " + operator + " {1})", this, right);
    }

    /**
     * {@code this AS alias}, for select lists.
     *
     * @param alias the column alias
     * @return the aliased expression; not meant to be nested in other expressions
     * @throws IllegalArgumentException if the alias is not an identifier
     */
    public SpatialExpression as(String alias) {
        if (alias == null || !ALIAS.matcher(alias).matches()) {
            throw new IllegalArgumentException("Not an alias: '" + alias + "'");
        }
        return sql("{0} AS " + alias, this);
    }

    // ==================== Rendering ====================

    /**
     * SQL with MyBatis-Plus {@code apply} placeholders ({@code {0}}, {@code {1}}, ...) indexing
     * {@link #getParams()}.
     *
     * @return the SQL
     */
    public String getSql() {
        return render(index -> "{" + index + "}");
    }

    /**
     * Parameter values, indexed by the placeholders of {@link #getSql()}.
     *
     * @return a new array of the values
     */
    public Object[] getParams() {
        return params.toArray();
    }

    /**
     * SQL with a JDBC {@code ?} for every parameter occurrence.
     *
     * @return the SQL
     */
    public String getJdbcSql() {
        return render(index -> "?");
    }

    /**
     * Parameter values in the order of the {@code ?} placeholders of {@link #getJdbcSql()}; a value
     * appears once per occurrence.
     *
     * @return the values
     */
    public List<Object> getJdbcParams() {
        List<Object> values = new ArrayList<>();
        for (Object part : parts) {
            if (part instanceof Integer index) {
                values.add(params.get(index));
            }
        }
        return values;
    }

    /**
     * Render the SQL with custom placeholders.
     *
     * @param placeholder renders the placeholder of the parameter with the given index into
     *                    {@link #getParams()}
     * @return the SQL
     */
    public String render(IntFunction<String> placeholder) {
        StringBuilder sql = new StringBuilder();
        for (Object part : parts) {
            if (part instanceof Integer index) {
                sql.append(placeholder.apply(index));
            } else {
                sql.append((String) part);
            }
        }
        return sql.toString();
    }

    /**
     * Number of distinct parameters.
     *
     * @return the parameter count
     */
    public int getParamCount() {
        return params.size();
    }

    List<Object> parts() {
        return parts;
    }

    List<Object> params() {
        return params;
    }

    static void appendText(List<Object> parts, String text) {
        if (text.isEmpty()) {
            return;
        }
        int last = parts.size() - 1;
        if (last >= 0 && parts.get(last) instanceof String previous) {
            parts.set(last, previous + text);
        } else {
            parts.add(text);
        }
    }

    /**
     * The SQL of {@link #getSql()} and a summary of the parameters, for logging.
     */
    @Override
    public String toString() {
        StringBuilder s = new StringBuilder(getSql());
        if (!params.isEmpty()) {
            s.append(" [");
            for (int i = 0; i < params.size(); i++) {
                Object p = params.get(i);
                if (i > 0) {
                    s.append(", ");
                }
                s.append('{').append(i).append("}=");
                if (p instanceof byte[] bytes) {
                    s.append("byte[").append(bytes.length).append(']');
                } else {
                    String text = String.valueOf(p);
                    s.append(text.length() > 64 ? text.substring(0, 61) + "..." : text);
                }
            }
            s.append(']');
        }
        return s.toString();
    }
}

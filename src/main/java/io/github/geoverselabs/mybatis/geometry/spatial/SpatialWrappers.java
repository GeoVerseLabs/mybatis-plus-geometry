package io.github.geoverselabs.mybatis.geometry.spatial;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.interfaces.Join;
import com.baomidou.mybatisplus.core.enums.SqlKeyword;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.baomidou.mybatisplus.core.toolkit.LambdaUtils;
import com.baomidou.mybatisplus.core.toolkit.support.ColumnCache;
import com.baomidou.mybatisplus.core.toolkit.support.LambdaMeta;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import org.apache.ibatis.reflection.property.PropertyNamer;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Use {@link SpatialExpression}s in MyBatis-Plus wrappers.
 *
 * <pre>{@code
 * Spatial sp = Spatial.get();
 * List<Warehouse> list = warehouseMapper.selectList(Wrappers.<Warehouse>lambdaQuery()
 *     .eq(Warehouse::getStatus, 1)
 *     .func(where(sp.nearby(column(Warehouse::getLocation), center, 5000)))
 *     .func(orderByAsc(sp.distanceSphere(column(Warehouse::getLocation), center))));
 * }</pre>
 *
 * <p>Conditions go through {@code wrapper.apply(sql, params)}, so they work in every wrapper
 * (query, update, lambda, nested). ORDER BY and select-list expressions register their parameters
 * in the wrapper's {@code paramNameValuePairs} and reference them as
 * {@code #{ew.paramNameValuePairs...}}, which MyBatis binds because wrapper SQL is dynamic.</p>
 *
 * <p>Requires MyBatis-Plus on the classpath; the rest of the {@code spatial} package does not.</p>
 */
public final class SpatialWrappers {

    /** Prefix of the parameter names registered by {@link #toSql(AbstractWrapper, SpatialExpression)}. */
    static final String PARAM_PREFIX = "MPGEOVAL";

    private SpatialWrappers() {
    }

    /**
     * The column of an entity property, resolved from MyBatis-Plus table metadata like lambda wrappers do.
     *
     * @param property the property getter, such as {@code Warehouse::getLocation}
     * @param <T>      the entity type
     * @return the column expression
     * @throws IllegalStateException if the entity has no MyBatis-Plus table metadata (its mapper is not
     *                               registered yet) or the property is not a column
     */
    public static <T> SpatialExpression column(SFunction<T, ?> property) {
        Objects.requireNonNull(property, "property");
        LambdaMeta meta = LambdaUtils.extract(property);
        String name = PropertyNamer.methodToProperty(meta.getImplMethodName());
        Class<?> entity = meta.getInstantiatedClass();
        Map<String, ColumnCache> columns = LambdaUtils.getColumnMap(entity);
        if (columns == null) {
            throw new IllegalStateException("No MyBatis-Plus table metadata for " + entity.getName()
                + "; is a mapper for it registered?");
        }
        ColumnCache column = columns.get(LambdaUtils.formatKey(name));
        if (column == null) {
            throw new IllegalStateException("Property '" + name + "' of " + entity.getName() + " is not a column");
        }
        return SpatialExpression.column(column.getColumn());
    }

    /**
     * Add a condition to a wrapper with {@code apply}.
     *
     * @param wrapper   the wrapper
     * @param condition the condition
     * @param <W>       the wrapper type
     * @return the wrapper
     */
    public static <W extends Join<W>> W apply(W wrapper, SpatialExpression condition) {
        Objects.requireNonNull(condition, "condition");
        return wrapper.apply(condition.getSql(), condition.getParams());
    }

    /**
     * A condition for {@code wrapper.func(...)}, {@code and(...)}, {@code or(...)} or {@code not(...)}.
     *
     * @param condition the condition
     * @param <W>       the wrapper type
     * @return the consumer adding the condition
     */
    public static <W extends Join<W>> Consumer<W> where(SpatialExpression condition) {
        Objects.requireNonNull(condition, "condition");
        return wrapper -> apply(wrapper, condition);
    }

    /**
     * Append {@code ORDER BY expression ASC} for {@code wrapper.func(...)}; combines with the wrapper's
     * own {@code orderBy} calls in call order.
     *
     * @param expression the sort expression, such as a distance
     * @param <W>        the wrapper type
     * @return the consumer
     */
    public static <W extends AbstractWrapper<?, ?, W>> Consumer<W> orderByAsc(SpatialExpression expression) {
        Objects.requireNonNull(expression, "expression");
        return wrapper -> orderBy(wrapper, expression, true);
    }

    /**
     * Append {@code ORDER BY expression DESC} for {@code wrapper.func(...)}.
     *
     * @param expression the sort expression
     * @param <W>        the wrapper type
     * @return the consumer
     */
    public static <W extends AbstractWrapper<?, ?, W>> Consumer<W> orderByDesc(SpatialExpression expression) {
        Objects.requireNonNull(expression, "expression");
        return wrapper -> orderBy(wrapper, expression, false);
    }

    /**
     * Append an ORDER BY item.
     *
     * @param wrapper    the wrapper
     * @param expression the sort expression
     * @param ascending  ASC or DESC
     * @param <W>        the wrapper type
     * @return the wrapper
     */
    public static <W extends AbstractWrapper<?, ?, W>> W orderBy(W wrapper, SpatialExpression expression,
                                                                 boolean ascending) {
        String sql = toSql(wrapper, expression);
        wrapper.getExpression().add(SqlKeyword.ORDER_BY, () -> sql, ascending ? SqlKeyword.ASC : SqlKeyword.DESC);
        return wrapper;
    }

    /**
     * SQL for places of a wrapper that take SQL text without parameters, such as
     * {@code QueryWrapper.select(...)}, {@code orderByAsc(...)} or {@code last(...)}: the parameters
     * are registered in the wrapper and referenced as {@code #{ew.paramNameValuePairs.MPGEOVALn}}.
     *
     * <pre>{@code
     * QueryWrapper<Warehouse> w = new QueryWrapper<>();
     * w.select("id", "name", SpatialWrappers.toSql(w, sp.distanceSphere("location", center).as("distance")));
     * }</pre>
     *
     * <p>The SQL is only valid together with this wrapper.</p>
     *
     * @param wrapper    the wrapper that will carry the parameters
     * @param expression the expression
     * @return the SQL
     */
    public static String toSql(AbstractWrapper<?, ?, ?> wrapper, SpatialExpression expression) {
        Objects.requireNonNull(wrapper, "wrapper");
        Objects.requireNonNull(expression, "expression");
        Map<String, Object> pairs = wrapper.getParamNameValuePairs();
        String prefix = wrapper.getParamAlias() + Constants.WRAPPER_PARAM_MIDDLE;
        Object[] params = expression.getParams();
        String[] names = new String[params.length];
        int seq = pairs.size();
        for (int i = 0; i < params.length; i++) {
            String name;
            do {
                name = PARAM_PREFIX + (++seq);
            } while (pairs.containsKey(name));
            pairs.put(name, params[i]);
            names[i] = name;
        }
        return expression.render(index -> "#{" + prefix + names[index] + "}");
    }
}

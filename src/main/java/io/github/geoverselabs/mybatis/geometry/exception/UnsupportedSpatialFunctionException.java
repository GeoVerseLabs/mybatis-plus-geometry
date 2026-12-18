package io.github.geoverselabs.mybatis.geometry.exception;

import io.github.geoverselabs.mybatis.geometry.spatial.SpatialFunction;

/**
 * Thrown when SQL is built for a spatial function that the target database cannot evaluate with the
 * meaning the library defines for it.
 *
 * <p>The exception is raised while the SQL is built, before anything is sent to the database, so an
 * unsupported call fails the same way on every environment instead of producing different results.</p>
 */
public class UnsupportedSpatialFunctionException extends UnsupportedOperationException {

    private final String dialect;

    private final SpatialFunction function;

    /**
     * Create the exception.
     *
     * @param dialect  name of the spatial dialect
     * @param function the unsupported function
     * @param hint     how to achieve the result instead, or null
     */
    public UnsupportedSpatialFunctionException(String dialect, SpatialFunction function, String hint) {
        super(dialect + " does not support spatial function " + function
            + (hint == null || hint.isEmpty() ? "" : ": " + hint));
        this.dialect = dialect;
        this.function = function;
    }

    /**
     * Name of the spatial dialect that does not support the function.
     *
     * @return the dialect name
     */
    public String getDialect() {
        return dialect;
    }

    /**
     * The unsupported function.
     *
     * @return the function
     */
    public SpatialFunction getFunction() {
        return function;
    }
}

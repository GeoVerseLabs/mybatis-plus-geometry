package io.github.geoverselabs.mybatis.geometry.spatial;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A parsed SQL template: literal text with {@code {0}}, {@code {1}}, ... argument references.
 *
 * <p>Only a brace followed by decimal digits and a closing brace is a reference; every other brace is
 * literal text. An argument may be referenced several times or not at all; its bound parameters are
 * shared by all references.</p>
 */
final class SqlTemplate {

    /** Literal {@code String}s and {@code Integer} argument indexes. */
    private final List<Object> segments;

    private final String source;

    private final int maxIndex;

    private SqlTemplate(String source, List<Object> segments, int maxIndex) {
        this.source = source;
        this.segments = segments;
        this.maxIndex = maxIndex;
    }

    /**
     * Parse a template.
     *
     * @param template the template text
     * @return the parsed template
     * @throws IllegalArgumentException if the template is null or blank
     */
    static SqlTemplate parse(String template) {
        if (template == null || template.isBlank()) {
            throw new IllegalArgumentException("SQL template must not be blank");
        }
        List<Object> segments = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int maxIndex = -1;
        int length = template.length();
        int i = 0;
        while (i < length) {
            char c = template.charAt(i);
            if (c == '{') {
                int j = i + 1;
                while (j < length && isAsciiDigit(template.charAt(j)) && j - i <= 4) {
                    j++;
                }
                if (j > i + 1 && j < length && template.charAt(j) == '}') {
                    if (text.length() > 0) {
                        segments.add(text.toString());
                        text.setLength(0);
                    }
                    int index = Integer.parseInt(template, i + 1, j, 10);
                    segments.add(index);
                    maxIndex = Math.max(maxIndex, index);
                    i = j + 1;
                    continue;
                }
            }
            text.append(c);
            i++;
        }
        if (text.length() > 0) {
            segments.add(text.toString());
        }
        return new SqlTemplate(template, Collections.unmodifiableList(segments), maxIndex);
    }

    /**
     * Highest argument index referenced, or -1 when the template references no argument.
     *
     * @return the highest index
     */
    int maxIndex() {
        return maxIndex;
    }

    /**
     * The template text.
     *
     * @return the source
     */
    String source() {
        return source;
    }

    /**
     * Substitute the arguments. Parameters of each referenced argument are appended once, in order of
     * first reference, and every reference to that argument points at them.
     *
     * @param args the arguments; at least {@link #maxIndex()} + 1 of them
     * @return the resulting expression
     * @throws IllegalArgumentException if an argument is missing or null
     */
    SpatialExpression apply(SpatialExpression... args) {
        Objects.requireNonNull(args, "args");
        if (args.length <= maxIndex) {
            throw new IllegalArgumentException("SQL template '" + source + "' references argument {" + maxIndex
                + "} but only " + args.length + " argument(s) were given");
        }
        List<Object> parts = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        int[] offsets = new int[args.length];
        Arrays.fill(offsets, -1);
        for (Object segment : segments) {
            if (segment instanceof String text) {
                SpatialExpression.appendText(parts, text);
                continue;
            }
            int index = (Integer) segment;
            SpatialExpression arg = args[index];
            if (arg == null) {
                throw new IllegalArgumentException("Argument {" + index + "} of SQL template '" + source + "' is null");
            }
            if (offsets[index] < 0) {
                offsets[index] = params.size();
                params.addAll(arg.params());
            }
            int offset = offsets[index];
            for (Object part : arg.parts()) {
                if (part instanceof Integer paramIndex) {
                    parts.add(offset + paramIndex);
                } else {
                    SpatialExpression.appendText(parts, (String) part);
                }
            }
        }
        return new SpatialExpression(parts, params);
    }

    @Override
    public String toString() {
        return source;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }
}

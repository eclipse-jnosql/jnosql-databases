/*
 *  Copyright (c) 2026 Contributors to the Eclipse Foundation
 *   All rights reserved. This program and the accompanying materials
 *   are made available under the terms of the Eclipse Public License 2.0
 *   and Apache License v2.0 which accompanies this distribution.
 *   The Eclipse Public License is available at https://www.eclipse.org/legal/epl-2.0
 *   and the Apache License v2.0 is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 *   You may elect to redistribute this code under either of these licenses.
 *
 *   Contributors:
 *
 *   Otavio Santana
 */
package org.eclipse.jnosql.communication.driver;

import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.function.EvaluableFunction;
import org.eclipse.jnosql.communication.function.NativeFunction;

import java.util.Map;
import java.util.Optional;

/**
 * Detects values that depend on stored attributes: a {@link ReferenceToken}, which names another attribute, and a
 * {@link NativeFunction}, which is computed by the database.
 * <p>
 * Lazy values, such as an {@link EvaluableFunction} or a temporal value, are never read here, so they are evaluated
 * only once by the driver that consumes them as ordinary values.
 * <pre>{@code
 * ReferenceTokens.contains(Value.of(ReferenceToken.of("minimumStock"))); // true
 * ReferenceTokens.calculated(Value.of(42));                              // Optional.empty()
 * }</pre>
 */
public final class ReferenceTokens {

    private static final String SEMISTRUCTURED_PACKAGE = "org.eclipse.jnosql.communication.semistructured";

    private ReferenceTokens() {
    }

    /**
     * Checks whether a value is a reference to a stored attribute, or a collection that has one.
     *
     * @param value the value
     * @return {@code true} when a {@link ReferenceToken} would be consumed as a literal
     * @throws NullPointerException when the value is null
     */
    public static boolean contains(Value value) {
        return containsReference(content(value));
    }

    private static boolean containsReference(Object content) {
        if (content instanceof ReferenceToken) {
            return true;
        }
        if (content instanceof Value wrapped && !isLazy(wrapped)) {
            return containsReference(content(wrapped));
        }
        if (content instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(ReferenceTokens::containsReference);
        }
        if (content instanceof Iterable<?> items) {
            for (Object item : items) {
                if (containsReference(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Finds the stored-attribute dependency of an assignment value.
     *
     * @param value the assigned value
     * @return the {@link NativeFunction} or {@link ReferenceToken}, or empty for an ordinary value
     * @throws NullPointerException when the value is null
     */
    public static Optional<Object> calculated(Value value) {
        var content = content(value);
        if (content instanceof NativeFunction || content instanceof ReferenceToken) {
            return Optional.of(content);
        }
        return Optional.empty();
    }

    private static Object content(Value value) {
        Object content = java.util.Objects.requireNonNull(value, "value is required");
        while (content instanceof Value wrapped && !isLazy(wrapped)) {
            content = wrapped.get();
        }
        return content;
    }

    private static boolean isLazy(Value value) {
        return value instanceof EvaluableFunction || SEMISTRUCTURED_PACKAGE.equals(value.getClass().getPackageName());
    }
}

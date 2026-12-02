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
package org.eclipse.jnosql.databases.mongodb.communication;

import org.bson.Document;
import org.bson.conversions.Bson;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.semistructured.Element;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/**
 * Builds a MongoDB aggregation-pipeline update for {@code UPDATE ... SET} assignments that are calculated from
 * stored attributes, such as {@code SET stock = stock - 1}.
 * <p>
 * The pipeline has a single {@code $set} stage, so every expression is evaluated against the document as it was
 * before the update and {@code SET a = b, b = a} swaps the values. The update of one document is atomic, while
 * {@code updateMany} is not atomic across documents. Ordinary values are wrapped in {@code $literal}.
 * Assignments without a calculated value keep using the classic update document.
 */
final class NativeFunctionUpdate {

    private NativeFunctionUpdate() {
    }

    /**
     * Builds the pipeline when at least one assignment is calculated.
     *
     * @param sets the assignments
     * @return the pipeline, or empty when every assignment is an ordinary value
     * @throws UnsupportedOperationException when an assignment cannot be translated or is repeated
     */
    static Optional<List<Bson>> pipeline(List<Element> sets) {
        var calculated = sets.stream().anyMatch(set -> ReferenceTokens.calculated(set.value()).isPresent());
        if (!calculated) {
            sets.stream().filter(set -> ReferenceTokens.contains(set.value())).findFirst().ifPresent(set -> {
                throw new UnsupportedOperationException("The MongoDB driver does not support an attribute reference "
                        + "inside the collection assigned to " + set.name());
            });
            return Optional.empty();
        }
        var fields = new Document();
        var names = new HashSet<String>();
        for (Element set : sets) {
            var field = DocumentQueryConversor.field(set.name());
            if (!names.add(field)) {
                throw new UnsupportedOperationException("The MongoDB driver does not support assigning the field "
                        + field + " more than once in a calculated update");
            }
            var content = ReferenceTokens.calculated(set.value());
            if (content.isPresent()) {
                fields.append(field, NativeFunctionFilter.calculated(content.get()));
            } else if (ReferenceTokens.contains(set.value())) {
                throw new UnsupportedOperationException("The MongoDB driver does not support an attribute reference "
                        + "inside the collection assigned to " + set.name());
            } else {
                fields.append(field, new Document("$literal", MongoDBUtils.convert(set.value())));
            }
        }
        return Optional.of(List.of(new Document("$set", fields)));
    }
}

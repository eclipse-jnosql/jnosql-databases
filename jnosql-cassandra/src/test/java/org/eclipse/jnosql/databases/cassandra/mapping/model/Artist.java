/*
 *  Copyright (c) 2022 Contributors to the Eclipse Foundation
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
package org.eclipse.jnosql.databases.cassandra.mapping.model;

import jakarta.nosql.Entity;

import java.util.List;

@Entity
public class Artist extends BaseArtist {

    Artist() {
    }

    Artist(long id, String name, int age, List<String> phones, String ignore) {
        super(id, name, age, phones, ignore);
    }

    public static ArtistBuilder builder() {
        return new ArtistBuilder();
    }
}

/*
 *  Copyright (c) 2025 Contributors to the Eclipse Foundation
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
package org.eclipse.jnosql.databases.oracle.communication;

import org.eclipse.jnosql.communication.driver.LikeEscape;

import java.util.Set;

enum OracleNoSqlLikeConverter {
    INSTANCE;

    private static final Set<Character> META = Set.of(
            '.', '^', '$', '*', '+', '?', '(', ')', '[', ']', '{', '}', '\\', '|'
    );

    /**
     * SQL LIKE (%, _) -> pattern bound to Oracle NoSQL regex_like.
     * Examples:
     *   "Lu%"   -> "Lu.*"
     *   "%Lu"   -> ".*Lu"
     *   "%Lu%"  -> ".*Lu.*"
     *   "Lu"    -> "Lu"        // exact match equivalent in regex_like
     *   "a.c"   -> "a\\.c"     // '.' escaped once for the bound regex parser
     */
    String convert(Object value) {
        if (value == null) return ""; // let caller decide behavior for empty
        String like = value.toString();
        StringBuilder out = new StringBuilder(like.length());

        for (int i = 0; i < like.length(); i++) {
            char c = like.charAt(i);
            switch (c) {
                case '%': out.append(".*"); break; // zero or more
                case '_': out.append('.');  break; // exactly one
                default:
                    appendEscaped(out, c);
            }
        }
        return out.toString();
    }

    /**
     * SQL LIKE with an escape character -> pattern bound to Oracle NoSQL regex_like. The regular expression syntax
     * of Oracle NoSQL has no flags and no character classes, so the literals are escaped one by one and the wildcards
     * do not match line terminators.
     *
     * @param pattern the LIKE pattern
     * @param escape  the escape character
     * @return the regular expression
     * @throws IllegalArgumentException when the escape or the pattern is not valid
     */
    String convert(String pattern, String escape) {
        LikeEscape.requireEscape(escape);
        var out = new StringBuilder();
        for (var token : LikeEscape.tokenize(pattern, escape)) {
            out.append(switch (token.kind()) {
                case ONE -> ".";
                case MANY -> ".*";
                case LITERAL -> literal(token.codePoint());
            });
        }
        return out.toString();
    }

    private String literal(int codePoint) {
        var text = new StringBuilder();
        if (codePoint < Character.MIN_SUPPLEMENTARY_CODE_POINT) {
            appendEscaped(text, (char) codePoint);
        } else {
            text.appendCodePoint(codePoint);
        }
        return text.toString();
    }

    /** Contains: equivalent to SQL LIKE %term% */
    String contains(String term) {
        return ".*" + escape(term) + ".*";
    }

    /** Starts with: equivalent to SQL LIKE term% */
    String startsWith(String term) {
        return escape(term) + ".*";
    }

    /** Ends with: equivalent to SQL LIKE %term */
    String endsWith(String term) {
        return ".*" + escape(term);
    }


    private String escape(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            appendEscaped(out, c);
        }
        return out.toString();
    }

    private void appendEscaped(StringBuilder out, char c) {
        if (META.contains(c)) {
            out.append('\\');
        }
        out.append(c);
    }
}

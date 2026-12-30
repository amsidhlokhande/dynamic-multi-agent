package com.amsidh.mvc.dto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class DtoLists {

    private DtoLists() {
    }

    /**
     * Returns an unmodifiable defensive copy of {@code source} while preserving
     * {@code null} lists and {@code null} elements so downstream validators can
     * report exact domain errors instead of failing during deserialization.
     */
    static <T> List<T> immutableCopy(List<T> source) {
        if (source == null) {
            return null;
        }
        if (source.isEmpty()) {
            return List.of();
        }
        for (T element : source) {
            if (element == null) {
                return Collections.unmodifiableList(new ArrayList<>(source));
            }
        }
        return List.copyOf(source);
    }
}

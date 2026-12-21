package io.github.xsend.core.web;

import io.github.xsend.core.PathSafety;
import io.github.xsend.core.SourceFile;
import io.github.xsend.core.XsendException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class WebShares {
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    synchronized void replace(List<SourceFile> files) throws XsendException {
        Map<String, Entry> next = new LinkedHashMap<>();
        if (files != null) {
            for (SourceFile file : files) {
                if (file == null) continue;
                String path = PathSafety.normalizeRelativePath(file.getRelativePath());
                if (file.getSize() < 0) throw new XsendException("bad_message", "Negative shared file size");
                String id = UUID.randomUUID().toString();
                next.put(id, new Entry(id, path, file.getSize(), file));
            }
        }
        entries.clear();
        entries.putAll(next);
    }

    synchronized List<WebEntrySnapshot.Share> snapshot() {
        List<WebEntrySnapshot.Share> result = new ArrayList<>();
        for (Entry entry : entries.values()) {
            result.add(new WebEntrySnapshot.Share(entry.id, entry.path, entry.size));
        }
        return result;
    }

    synchronized Entry get(String id) {
        return id == null ? null : entries.get(id);
    }

    synchronized void clear() {
        entries.clear();
    }

    static final class Entry {
        final String id;
        final String path;
        final long size;
        final SourceFile source;
        Entry(String id, String path, long size, SourceFile source) {
            this.id = id;
            this.path = path;
            this.size = size;
            this.source = source;
        }
    }
}

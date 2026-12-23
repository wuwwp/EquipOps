package com.equipops.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.equipops.shared.config.EquipOpsProperties;

import tools.jackson.databind.json.JsonMapper;

@Component
public class AllowlistStore {

    private static final Logger log = LoggerFactory.getLogger(AllowlistStore.class);
    private static final JsonMapper PLAIN_MAPPER = JsonMapper.builder().build();

    private final Path path;
    private FileTime lastModified;
    private long lastSize = -1;
    private Allowlist cached;

    public AllowlistStore(EquipOpsProperties properties) {
        String configured = properties.agent().allowlistFile();
        this.path = (configured == null || configured.isBlank()) ? null : Path.of(configured);
    }

    public record Entry(
            String chunk_id,
            String doc_id,
            String title,
            int page,
            String section,
            String file_hash,
            String text_hash,
            String normalized_text,
            String license_status,
            String license_tag,
            List<String> applicable_equipment_types) {
    }

    public record Allowlist(String index_version, String tokenizer_version, Map<String, Entry> entries) {
    }

    public Allowlist current() {
        if (path == null) {
            return null;
        }
        synchronized (this) {
            try {
                if (!Files.isRegularFile(path)) {
                    cached = null;
                    lastModified = null;
                    lastSize = -1;
                    return null;
                }
                FileTime modified = Files.getLastModifiedTime(path);
                long size = Files.size(path);
                if (cached == null || !modified.equals(lastModified) || size != lastSize) {
                    Allowlist loaded = load(path);
                    cached = loaded;
                    lastModified = modified;
                    lastSize = size;
                }
                return cached;
            } catch (RuntimeException | IOException exception) {
                log.warn("Unable to load RAG allowlist file; failing closed [type={}]",
                        exception.getClass().getSimpleName());
                cached = null;
                return null;
            }
        }
    }

    private static Allowlist load(Path file) throws IOException {
        RawAllowlist raw = PLAIN_MAPPER.readValue(Files.readString(file), RawAllowlist.class);
        if (raw == null || raw.index_version() == null || raw.index_version().isBlank() || raw.entries() == null) {
            return null;
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (Entry entry : raw.entries()) {
            if (entry != null && entry.chunk_id() != null) {
                entries.put(entry.chunk_id(), entry);
            }
        }
        return new Allowlist(raw.index_version(), raw.tokenizer_version(), Map.copyOf(entries));
    }

    private record RawAllowlist(String corpus_version, String index_version, String tokenizer_version,
                                List<Entry> entries) {
    }
}
ALTER TABLE samples ADD COLUMN time_origin TEXT;
ALTER TABLE host_clock_state ADD COLUMN boot_identity TEXT;
ALTER TABLE host_clock_state ADD COLUMN boot_source TEXT NOT NULL DEFAULT 'UNVERIFIED';
ALTER TABLE host_clock_state ADD COLUMN boot_confidence TEXT NOT NULL DEFAULT 'UNVERIFIED';
UPDATE host_clock_state SET boot_identity='count:' || system_boot_count,
    boot_source='BOOT_COUNT',boot_confidence='STRONG'
    WHERE system_boot_count>=0 AND host_boot_generation IS NOT NULL;
CREATE TABLE host_boot_fallback (
    id INTEGER PRIMARY KEY CHECK (id=1),
    generation INTEGER NOT NULL DEFAULT 0 CHECK (generation>=0),
    last_elapsed_ms INTEGER
);
INSERT INTO host_boot_fallback(id) VALUES(1);

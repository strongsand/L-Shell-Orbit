CREATE TABLE host_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    beacon_id TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0, 1)),
    dish_generation TEXT NOT NULL,
    last_counter INTEGER,
    last_uptime INTEGER,
    last_boot_count INTEGER,
    records INTEGER NOT NULL DEFAULT 0,
    last_collection_ms INTEGER,
    last_trim_ms INTEGER NOT NULL DEFAULT 0,
    start_issue INTEGER NOT NULL DEFAULT 0,
    acknowledged_sequence INTEGER NOT NULL DEFAULT 0,
    last_sync_ms INTEGER,
    paired_at_ms INTEGER,
    unacked_records INTEGER NOT NULL DEFAULT 0,
    dish_id TEXT
);
CREATE TABLE samples (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp_ms INTEGER NOT NULL,
    captured_ms INTEGER NOT NULL,
    download_mbps REAL,
    upload_mbps REAL,
    latency_ms REAL,
    loss_percent REAL,
    signal_snr REAL,
    power_watts REAL,
    connectivity TEXT,
    dish_uptime INTEGER,
    dish_generation TEXT NOT NULL,
    dish_counter INTEGER,
    capture_elapsed_ms INTEGER,
    capture_boot TEXT,
    time_valid INTEGER NOT NULL DEFAULT 0 CHECK (time_valid IN (0,1)),
    capture_elapsed_realtime_ms INTEGER,
    host_boot_generation TEXT,
    time_origin TEXT,
    dish_id TEXT
);
CREATE TABLE dish_cursors (
    dish_id TEXT NOT NULL PRIMARY KEY,
    dish_generation TEXT NOT NULL,
    last_counter INTEGER,
    last_uptime INTEGER,
    last_boot_count INTEGER
);
CREATE INDEX samples_time ON samples(timestamp_ms);
CREATE UNIQUE INDEX samples_dish_counter ON samples(dish_generation, dish_counter)
    WHERE dish_counter IS NOT NULL;
CREATE INDEX samples_time_valid ON samples(time_valid,sequence);

CREATE INDEX samples_host_boot_time ON samples(host_boot_generation,time_valid,sequence);
CREATE INDEX samples_capture_session_time ON samples(capture_boot,time_valid,sequence);
CREATE TABLE host_clock_state (
    id INTEGER PRIMARY KEY CHECK (id=1),
    host_boot_generation TEXT,
    system_boot_count INTEGER,
    last_wall_ms INTEGER,
    last_elapsed_ms INTEGER,
    boot_identity TEXT,
    boot_source TEXT NOT NULL DEFAULT 'UNVERIFIED',
    boot_confidence TEXT NOT NULL DEFAULT 'UNVERIFIED'
);
INSERT INTO host_clock_state(id) VALUES(1);
CREATE TABLE host_boot_anchors (
    host_boot_generation TEXT PRIMARY KEY,
    anchor_wall_clock_ms INTEGER NOT NULL,
    anchor_elapsed_realtime_ms INTEGER NOT NULL,
    clock_changed INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE legacy_capture_anchors (
    capture_boot TEXT PRIMARY KEY,
    anchor_wall_clock_ms INTEGER NOT NULL,
    anchor_elapsed_realtime_ms INTEGER NOT NULL
);
CREATE TABLE host_boot_fallback (
    id INTEGER PRIMARY KEY CHECK (id=1),
    generation INTEGER NOT NULL DEFAULT 0 CHECK (generation>=0),
    last_elapsed_ms INTEGER
);
INSERT INTO host_boot_fallback(id) VALUES(1);

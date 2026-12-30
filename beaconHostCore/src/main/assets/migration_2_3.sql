ALTER TABLE samples ADD COLUMN capture_elapsed_realtime_ms INTEGER;
ALTER TABLE samples ADD COLUMN host_boot_generation TEXT;
CREATE INDEX samples_host_boot_time ON samples(host_boot_generation,time_valid,sequence);
CREATE INDEX samples_capture_session_time ON samples(capture_boot,time_valid,sequence);
CREATE TABLE host_clock_state (
    id INTEGER PRIMARY KEY CHECK (id=1),
    host_boot_generation TEXT,
    system_boot_count INTEGER,
    last_wall_ms INTEGER,
    last_elapsed_ms INTEGER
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
INSERT INTO legacy_capture_anchors(capture_boot,anchor_wall_clock_ms,anchor_elapsed_realtime_ms)
SELECT s.capture_boot,s.captured_ms,s.capture_elapsed_ms FROM samples s
WHERE s.time_valid=1 AND s.capture_boot IS NOT NULL AND s.capture_boot<>''
AND s.capture_elapsed_ms BETWEEN 0 AND 3155760000000
AND s.captured_ms>1577836800000 AND s.captured_ms<4102444800000
AND s.sequence=(SELECT min(v.sequence) FROM samples v WHERE v.capture_boot=s.capture_boot AND v.time_valid=1)
AND NOT EXISTS(SELECT 1 FROM samples v WHERE v.capture_boot=s.capture_boot AND v.time_valid=1 AND
    (v.capture_elapsed_ms IS NULL OR v.capture_elapsed_ms<0 OR v.capture_elapsed_ms>3155760000000
    OR v.captured_ms<=1577836800000 OR v.captured_ms>=4102444800000
    OR abs((v.captured_ms-v.capture_elapsed_ms)-(s.captured_ms-s.capture_elapsed_ms))>120000));

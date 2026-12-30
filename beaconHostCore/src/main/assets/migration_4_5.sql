ALTER TABLE samples ADD COLUMN dish_id TEXT;
ALTER TABLE host_state ADD COLUMN dish_id TEXT;
CREATE TABLE dish_cursors (
    dish_id TEXT NOT NULL PRIMARY KEY,
    dish_generation TEXT NOT NULL,
    last_counter INTEGER,
    last_uptime INTEGER,
    last_boot_count INTEGER
);

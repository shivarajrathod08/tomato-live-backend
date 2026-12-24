ALTER TABLE riders
    ADD COLUMN last_latitude DOUBLE PRECISION,
    ADD COLUMN last_longitude DOUBLE PRECISION,
    ADD COLUMN location_updated_at TIMESTAMPTZ;

ALTER TABLE riders
    ADD CONSTRAINT chk_riders_location_all_or_none
        CHECK (
            (last_latitude IS NULL AND last_longitude IS NULL AND location_updated_at IS NULL)
            OR (last_latitude IS NOT NULL AND last_longitude IS NOT NULL AND location_updated_at IS NOT NULL)
        ),
    ADD CONSTRAINT chk_riders_last_latitude
        CHECK (last_latitude IS NULL OR (last_latitude BETWEEN -90 AND 90)),
    ADD CONSTRAINT chk_riders_last_longitude
        CHECK (last_longitude IS NULL OR (last_longitude BETWEEN -180 AND 180));

-- The daily job video.purge-raw (VID-22, §8.11): AVAILABLE videos whose raw upload is still kept, oldest published
-- first, so the run finds the ones past video.raw.retention-days-after-available without reading every video.
CREATE INDEX videos_raw_purge_idx ON videos (published_at, id) WHERE status = 'AVAILABLE' AND raw_deleted_at IS NULL;

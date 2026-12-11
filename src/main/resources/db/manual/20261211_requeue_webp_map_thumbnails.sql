-- Run after deploying the WebP decoder fix. Use a small photo ID range per run.
-- While a row is pending, the map API falls back to the original image.
-- Set a real range before running. Zeroes make the script a no-op by default.
SET @first_photo_id = 0;
SET @last_photo_id = 0;

SELECT photo_id, thumbnail_path, thumbnail_attempts
FROM photo
WHERE photo_id BETWEEN @first_photo_id AND @last_photo_id
  AND thumbnail_path = CONCAT(file_path, '.map-s.jpg')
  AND LOWER(RIGHT(file_path, 5)) = '.webp'
ORDER BY photo_id;

UPDATE photo
SET thumbnail_path = NULL,
    thumbnail_attempts = 0,
    thumbnail_retry_at = NULL
WHERE photo_id BETWEEN @first_photo_id AND @last_photo_id
  AND thumbnail_path = CONCAT(file_path, '.map-s.jpg')
  AND LOWER(RIGHT(file_path, 5)) = '.webp';

SELECT ROW_COUNT() AS requeued_photos;
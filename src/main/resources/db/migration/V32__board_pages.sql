-- Extra board messages kept directly under each tier's board, in order: rows 11-20, 21-30.
ALTER TABLE tier ADD COLUMN board_page_ids BIGINT[];

-- Balances: several reminders before the balance runs out (e.g. 7, 3 and 1 days before),
-- instead of one "warn days". 0 to 5 days, each 1 to 365, no duplicates (the app checks it).
-- Empty = no reminders. Every balance gets 7, 3 and 1 (owner decision).
ALTER TABLE balances ADD COLUMN remind_days INT[] NOT NULL DEFAULT '{7,3,1}'
    CHECK (cardinality(remind_days) <= 5 AND 1 <= ALL (remind_days) AND 365 >= ALL (remind_days));

ALTER TABLE balances DROP COLUMN warn_days;

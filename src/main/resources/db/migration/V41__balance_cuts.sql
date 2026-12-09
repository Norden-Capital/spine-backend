-- Balances: several cuts (1 to 10), each with its own amount, how often and next date
-- (e.g. Contabo: $10.90 on the 13th, $6.60 on the 3rd, $8.50 on the 5th, every month).
-- The guess takes every cut away: start − sum of (cut dates after the start date) × amount.
CREATE TABLE balance_cuts (
    id           UUID          PRIMARY KEY,
    balance_id   UUID          NOT NULL REFERENCES balances (id) ON DELETE CASCADE,
    -- The order the person typed them in (0 = first).
    position     INT           NOT NULL CHECK (position >= 0),
    label        VARCHAR(60),
    amount       NUMERIC(14,2) NOT NULL CHECK (amount > 0),
    -- DAY / WEEK / MONTH / YEAR = every N units; TIMES_A_MONTH = N times a month, spread evenly.
    repeat_unit  VARCHAR(13)   NOT NULL CHECK (repeat_unit IN ('DAY', 'WEEK', 'MONTH', 'YEAR', 'TIMES_A_MONTH')),
    repeat_every INT           NOT NULL CHECK (repeat_every > 0),
    -- First date of the cut series; all its cut dates are counted from it.
    anchor_date  DATE          NOT NULL
);

CREATE INDEX balance_cuts_balance_idx ON balance_cuts (balance_id, position);

-- Each balance's single cut becomes its first cut (same series: the guess does not change).
INSERT INTO balance_cuts (id, balance_id, position, label, amount, repeat_unit, repeat_every, anchor_date)
SELECT gen_random_uuid(), id, 0, NULL, cut, repeat_unit, repeat_every, anchor_date FROM balances;

ALTER TABLE balances DROP COLUMN cut;
ALTER TABLE balances DROP COLUMN repeat_unit;
ALTER TABLE balances DROP COLUMN repeat_every;
ALTER TABLE balances DROP COLUMN anchor_date;

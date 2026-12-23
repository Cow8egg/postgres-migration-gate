-- Negative control. Converting in place removes v1's column during expansion.
ALTER TABLE account ALTER COLUMN amount TYPE bigint USING amount * 100;
ALTER TABLE account RENAME COLUMN amount TO cents;
GRANT SELECT, UPDATE(cents) ON account TO gate_v2;

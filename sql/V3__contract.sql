LOCK TABLE account IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF has_column_privilege('gate_v1', 'account', 'amount', 'UPDATE')
       OR EXISTS (SELECT FROM pg_roles WHERE rolname = 'gate_v1' AND rolcanlogin)
       OR EXISTS (SELECT FROM pg_stat_activity WHERE usename = 'gate_v1') THEN
        RAISE EXCEPTION 'retire v1 first' USING ERRCODE = 'P0101';
    END IF;
    IF NOT EXISTS (SELECT FROM approval.deadline WHERE expires_at <= clock_timestamp()) THEN
        RAISE EXCEPTION 'rollback window open or missing' USING ERRCODE = 'P0102';
    END IF;
END $$;
ALTER TABLE account ALTER COLUMN cents SET NOT NULL;
DROP TRIGGER synchronize ON account;
DROP FUNCTION synchronize_amount();
ALTER TABLE account DROP COLUMN amount;

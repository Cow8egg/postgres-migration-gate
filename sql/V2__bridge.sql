ALTER TABLE account ADD COLUMN cents bigint
    CHECK (cents BETWEEN -999999999999999 AND 999999999999999);
GRANT SELECT, UPDATE(cents) ON account TO gate_v2;

CREATE FUNCTION synchronize_amount() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    IF NEW.amount IS DISTINCT FROM OLD.amount THEN
        IF NEW.cents IS DISTINCT FROM OLD.cents AND NEW.cents <> NEW.amount * 100 THEN
            RAISE EXCEPTION 'inconsistent dual write';
        END IF;
        NEW.cents := NEW.amount * 100;
    ELSIF NEW.cents IS DISTINCT FROM OLD.cents THEN
        NEW.amount := NEW.cents / 100.00;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER synchronize BEFORE UPDATE ON account
FOR EACH ROW EXECUTE FUNCTION synchronize_amount();
ALTER TABLE account ADD CONSTRAINT consistent CHECK (cents = amount * 100) NOT VALID;

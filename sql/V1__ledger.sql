CREATE TABLE account (
    id integer PRIMARY KEY,
    amount numeric(15,2) NOT NULL CHECK (amount <> 'NaN')
);
CREATE TABLE receipt (
    operation integer PRIMARY KEY,
    account_id integer NOT NULL REFERENCES account,
    delta bigint NOT NULL CHECK (delta BETWEEN -100000 AND 100000)
);
INSERT INTO account SELECT n, (n - 100) / 100.00 FROM generate_series(0,256) n;

GRANT USAGE ON SCHEMA ${flyway:defaultSchema} TO gate_v1, gate_v2;
GRANT SELECT, UPDATE(amount) ON account TO gate_v1;
GRANT SELECT, INSERT ON receipt TO gate_v1, gate_v2;

-- A person's choice to be written to about suggestions that wait (off until they turn it on, for themselves only), and what the
-- schedule of that mail needs. `suggestion_mail_next_at` is the earliest time (epoch ms) of the next mail: a mail moves it a day on,
-- and turning the choice off and on again never moves it back, so that the day cannot be got around. `suggestion_mail_told_until` is
-- the time (epoch ms) up to which suggestions were already counted in a mail: only a suggestion first made after it is news, and 0
-- (the start of every choice) makes everything that waits news. Nothing is carried over: nobody is signed up.
ALTER TABLE users
    ADD COLUMN suggestion_mail            BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN suggestion_mail_next_at    BIGINT  NOT NULL DEFAULT 0,
    ADD COLUMN suggestion_mail_told_until BIGINT  NOT NULL DEFAULT 0;

-- A service account is no person: it can neither read mail nor decide anything.
ALTER TABLE users
    ADD CONSTRAINT ck_users_suggestion_mail_human CHECK (NOT (service_account AND suggestion_mail));

-- The round of the schedule looks at the few people who chose it, not at every account.
CREATE INDEX idx_users_suggestion_mail ON users (suggestion_mail_next_at)
    WHERE suggestion_mail AND NOT marked_as_deleted AND NOT service_account;

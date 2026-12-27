-- To set a new password without knowing the current one
ALTER TABLE user_security
    ADD COLUMN reset_code            VARCHAR(64)              NULL, -- sha-256 of the pending code, in hexadecimal
    ADD COLUMN reset_code_expires_at TIMESTAMP WITH TIME ZONE NULL, -- when that code stops working
    ADD CONSTRAINT uq_user_security_reset_code UNIQUE (reset_code);

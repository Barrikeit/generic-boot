-- Registration codes that expire. The ones from before have no date here: they count from registration_date
ALTER TABLE user_security
    ADD COLUMN verification_expires_at TIMESTAMP WITH TIME ZONE NULL; -- until when verification_token works

-- To find the accounts that nobody verified in time, which the application deletes
CREATE INDEX idx_user_security_unverified ON user_security (registration_date)
    WHERE verification_token IS NOT NULL;

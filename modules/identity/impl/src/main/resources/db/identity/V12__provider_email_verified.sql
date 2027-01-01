-- Whether Google or Apple said the email stored in the same row is verified (2026-12-31). Only a verified email is
-- handed to a payment partner (SignInEmails). Rows from before this script are unverified: nobody recorded what the
-- provider said, and the person's next sign-in does. The default also covers a server from before the script that is
-- still writing. Adding a column with a constant default rewrites nothing. Never edit this script once applied.
--
-- The ALTER needs the table to itself for an instant. Behind a long transaction it would wait, and every sign-in would
-- queue behind it, so it gives up after two seconds: Migrate fails, nothing is restarted, and the deploy is run again.
SET LOCAL lock_timeout = '2s';

ALTER TABLE identity.provider_links
    ADD COLUMN email_verified boolean NOT NULL DEFAULT false;

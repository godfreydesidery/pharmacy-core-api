-- QA run of 29 Nov 2026 (QA-AUTH-4, NIST SP 800-63B-4 §3.2.2): failed sign-ins from one client
-- address lock the account for that address only, so anyone who knows a staff login can no longer
-- keep its owner from signing in at the till. locked_ip_hash is the SHA-256 of the address whose
-- failures set the lock; null means the lock holds for every address (the account-wide ceiling, an
-- unknown address, or an older lock).
-- A nullable column without a default: nothing is rewritten or updated.
alter table access.users add column locked_ip_hash text;

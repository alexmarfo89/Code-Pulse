#!/usr/bin/env python3
"""Creates or updates a dashboard login.

The gateway authenticates against the `users` table with bcrypt, and there is
no self-service signup by design, so accounts are provisioned here.

    python scripts/create_user.py --email me@example.com

Reads the password from CODEPULSE_PASSWORD, or prompts when it is unset, so
credentials do not end up in shell history.

Dependencies: pip install -r scripts/requirements.txt
"""

from __future__ import annotations

import argparse
import getpass
import os
import sys

try:
    import bcrypt
    import psycopg2
except ImportError:
    print("missing dependencies; run: pip install -r scripts/requirements.txt", file=sys.stderr)
    raise SystemExit(2) from None

# bcrypt truncates silently at 72 bytes, which would make a longer password
# and its 72-byte prefix interchangeable.
MAX_PASSWORD_BYTES = 72
MIN_PASSWORD_LENGTH = 12

UPSERT = """
INSERT INTO users (email, password_hash)
VALUES (%s, %s)
ON CONFLICT (email) DO UPDATE SET password_hash = EXCLUDED.password_hash
RETURNING id, (xmax = 0) AS created
"""


def dsn() -> str:
    if url := os.environ.get("DATABASE_URL"):
        return url
    return (
        f"host={os.environ.get('DB_HOST', 'localhost')} "
        f"port={os.environ.get('DB_PORT', '5432')} "
        f"dbname={os.environ.get('DB_NAME', 'codepulse')} "
        f"user={os.environ.get('DB_USER', 'codepulse')} "
        f"password={os.environ.get('DB_PASSWORD', 'codepulse')}"
    )


def read_password() -> str:
    password = os.environ.get("CODEPULSE_PASSWORD")
    if not password:
        password = getpass.getpass("Password: ")
        if password != getpass.getpass("Confirm: "):
            print("passwords do not match", file=sys.stderr)
            raise SystemExit(1)

    if len(password) < MIN_PASSWORD_LENGTH:
        print(f"password must be at least {MIN_PASSWORD_LENGTH} characters", file=sys.stderr)
        raise SystemExit(1)
    if len(password.encode()) > MAX_PASSWORD_BYTES:
        print(f"password must be at most {MAX_PASSWORD_BYTES} bytes", file=sys.stderr)
        raise SystemExit(1)

    return password


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--email", required=True)
    parser.add_argument("--rounds", type=int, default=12, help="bcrypt cost factor")
    args = parser.parse_args()

    password_hash = bcrypt.hashpw(read_password().encode(), bcrypt.gensalt(args.rounds)).decode()

    with psycopg2.connect(dsn()) as connection, connection.cursor() as cursor:
        cursor.execute(UPSERT, (args.email.strip().lower(), password_hash))
        user_id, created = cursor.fetchone()

    print(f"{'created' if created else 'updated'} {args.email} ({user_id})")
    return 0


if __name__ == "__main__":
    sys.exit(main())

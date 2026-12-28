"""Keeps the contact list the marketing team reads. The scheduler runs it every night."""
import hashlib

from db import connect, many


def sync_contacts():
    with connect() as conn:
        for customer in many(conn, "SELECT id, email, first_name, last_name, country_code FROM sales.customers"):
            save_contact(conn, contact_of(customer))


def contact_of(customer):
    return {
        "customer_id": customer["id"],
        "full_name": display_name(customer),
        "email_hash": hashlib.sha256(customer["email"].lower().encode()).hexdigest(),
        "country_code": customer["country_code"],
        "email_domain": customer["email"].rsplit("@", 1)[-1].lower(),
    }


def display_name(customer):
    return " ".join(part for part in (customer["first_name"], customer["last_name"]) if part)


def save_contact(conn, contact):
    conn.execute(
        """
        INSERT INTO reporting.contacts (customer_id, full_name, email_hash, email_domain, country_code, refreshed_at)
        VALUES (%(customer_id)s, %(full_name)s, %(email_hash)s, %(email_domain)s, %(country_code)s, now())
        ON CONFLICT (customer_id) DO UPDATE SET
            full_name = EXCLUDED.full_name,
            email_hash = EXCLUDED.email_hash,
            email_domain = EXCLUDED.email_domain,
            country_code = EXCLUDED.country_code,
            refreshed_at = EXCLUDED.refreshed_at
        """,
        contact,
    )


if __name__ == "__main__":
    sync_contacts()

"""Issues the invoice of a paid order. The payment handler calls `issue_invoice`."""
from uuid import uuid4

from db import connect, one


def issue_invoice(order_id):
    with connect() as conn:
        order = load_order(conn, order_id)
        billing = billing_details(load_customer(conn, order["customer_id"]))
        save_invoice(conn, order, billing)


def load_order(conn, order_id):
    return one(conn, "SELECT id, customer_id, currency, gross_total FROM sales.orders WHERE id = %s", order_id)


def load_customer(conn, customer_id):
    return one(conn, "SELECT email, first_name, last_name FROM sales.customers WHERE id = %s", customer_id)


def billing_details(customer):
    return {
        "name": f"{customer['first_name']} {customer['last_name']}",
        "email": customer["email"].strip().lower(),
    }


def save_invoice(conn, order, billing):
    conn.execute(
        """
        INSERT INTO sales.invoices (id, order_id, customer_id, billing_name, billing_email, amount_due, currency, issued_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s, now())
        """,
        (uuid4(), order["id"], order["customer_id"], billing["name"], billing["email"], order["gross_total"], order["currency"]),
    )

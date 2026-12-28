"""One-off: run once, by hand, after `ship_name` was added to the orders. Nothing calls it."""
from db import connect


def backfill_ship_name():
    with connect() as conn:
        conn.execute(
            """
            UPDATE sales.orders o SET ship_name = c.first_name || ' ' || c.last_name
            FROM sales.customers c
            WHERE c.id = o.customer_id AND o.ship_name IS NULL
            """
        )


if __name__ == "__main__":
    backfill_ship_name()

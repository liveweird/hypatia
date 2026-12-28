"""Books the parcel of a paid order with the carrier."""
from uuid import uuid4

import carrier_client
from db import connect, one


def ship_order(order_id):
    with connect() as conn:
        order = one(
            conn,
            "SELECT id, ship_name, ship_country, gross_total FROM sales.orders WHERE id = %s AND status = 'paid'",
            order_id,
        )
        label = carrier_client.create_label(order["ship_name"], order["ship_country"])
        record_shipment(conn, order, label)
        conn.execute("UPDATE sales.orders SET status = 'shipped' WHERE id = %s", (order["id"],))


def record_shipment(conn, order, label):
    conn.execute(
        """
        INSERT INTO sales.shipments
            (id, order_id, recipient, country_code, carrier_country, declared_value, tracking_number, shipped_at)
        VALUES (%s, %s, %s, %s, %s, %s, %s, now())
        """,
        (
            uuid4(),
            order["id"],
            order["ship_name"],
            order["ship_country"],
            label["country"],
            order["gross_total"],
            label["tracking_number"],
        ),
    )

"""Takes an order from the shop's cart."""
from uuid import uuid4

import fx_client
from db import connect, one


def place_order(cart):
    """`cart` is the request's body: the customer, the currency, the address and the lines."""
    with connect() as conn:
        customer = one(conn, "SELECT id, country_code FROM sales.customers WHERE id = %s", cart["customer_id"])
        order_id = uuid4()
        create_order(conn, order_id, customer, cart)
        for position, item in enumerate(cart["lines"], start=1):
            add_line(conn, order_id, position, item)
        total_order(conn, order_id)
        refresh_contact_country(conn, customer["id"])
    return order_id


def create_order(conn, order_id, customer, cart):
    conn.execute(
        """
        INSERT INTO sales.orders
            (id, customer_id, status, currency, exchange_rate, ship_name, ship_country, item_count, placed_at)
        VALUES (%s, %s, 'new', %s, %s, %s, %s, %s, now())
        """,
        (
            order_id,
            customer["id"],
            cart["currency"],
            fx_client.rate_for(cart["currency"]),
            cart["ship_name"],
            cart.get("ship_country") or customer["country_code"],
            len(cart["lines"]),
        ),
    )


def add_line(conn, order_id, position, item):
    product = one(conn, "SELECT id, name, unit_price FROM sales.products WHERE id = %s", item["product_id"])
    line_id = uuid4()
    conn.execute(
        """
        INSERT INTO sales.order_lines (id, order_id, product_id, position, product_name, unit_price, quantity)
        VALUES (%s, %s, %s, %s, %s, %s, %s)
        """,
        (line_id, order_id, product["id"], position, product["name"], product["unit_price"], item["quantity"]),
    )
    conn.execute("UPDATE sales.order_lines SET line_total = unit_price * quantity WHERE id = %s", (line_id,))


def total_order(conn, order_id):
    conn.execute(
        """
        UPDATE sales.orders o SET net_total = t.net, tax_total = t.tax
        FROM (
            SELECT l.order_id, SUM(l.line_total) AS net, SUM(l.line_total * p.tax_rate) AS tax
            FROM sales.order_lines l
            JOIN sales.products p ON p.id = l.product_id
            WHERE l.order_id = %s
            GROUP BY l.order_id
        ) t
        WHERE o.id = t.order_id
        """,
        (order_id,),
    )
    conn.execute("UPDATE sales.orders SET gross_total = net_total + tax_total WHERE id = %s", (order_id,))


def refresh_contact_country(conn, customer_id):
    conn.execute(
        """
        UPDATE reporting.contacts k SET country_code = c.country_code
        FROM sales.customers c
        WHERE c.id = k.customer_id AND c.id = %s
        """,
        (customer_id,),
    )

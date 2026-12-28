"""Sales by day and country. The scheduler runs it every hour."""
from datetime import date

from db import connect


def refresh_daily_sales(day=None):
    day = day or date.today()
    with connect() as conn:
        conn.execute("DELETE FROM reporting.daily_sales WHERE day = %s", (day,))
        conn.execute(
            """
            INSERT INTO reporting.daily_sales (day, country_code, gross_sales, units_sold)
            SELECT o.placed_at::date, o.ship_country, SUM(o.gross_total), SUM(u.units)
            FROM sales.orders o
            JOIN (
                SELECT order_id, SUM(quantity) AS units FROM sales.order_lines GROUP BY order_id
            ) u ON u.order_id = o.id
            WHERE o.placed_at::date = %s AND o.status <> 'cancelled'
            GROUP BY 1, 2
            """,
            (day,),
        )


if __name__ == "__main__":
    refresh_daily_sales()

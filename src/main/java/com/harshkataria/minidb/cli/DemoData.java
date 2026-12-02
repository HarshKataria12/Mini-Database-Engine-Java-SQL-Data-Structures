package com.harshkataria.minidb.cli;

import com.harshkataria.minidb.Session;

import java.util.Random;

/** Generates a small, deterministic e-commerce dataset for trying out the engine. */
public final class DemoData {
    private DemoData() {}

    private static final String[] CITIES = {"Berlin", "Munich", "Hamburg", "Cologne", "Frankfurt", "Stuttgart", "Leipzig", "Dresden"};
    private static final String[] CATEGORIES = {"books", "electronics", "garden", "toys", "kitchen", "sports"};
    private static final String[] FIRST = {"Anna", "Ben", "Clara", "David", "Emma", "Felix", "Greta", "Hans", "Ida", "Jonas", "Klara", "Lukas"};
    private static final String[] LAST = {"Meyer", "Schmidt", "Fischer", "Weber", "Wagner", "Becker", "Hoffmann", "Koch"};

    /** Loads customers, products, orders and order_items. Safe to call once on an empty database. */
    public static String load(Session s) {
        Random rnd = new Random(7);
        s.execute("CREATE TABLE customers (id INT PRIMARY KEY, name VARCHAR(60) NOT NULL, city VARCHAR(30), age INT, vip BOOLEAN)");
        s.execute("CREATE TABLE products (id INT PRIMARY KEY, title VARCHAR(80) NOT NULL, category VARCHAR(30), price DOUBLE)");
        s.execute("CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT NOT NULL, placed_on VARCHAR(10), status VARCHAR(12))");
        s.execute("CREATE TABLE order_items (id INT PRIMARY KEY, order_id INT NOT NULL, product_id INT NOT NULL, qty INT)");
        s.execute("CREATE INDEX idx_customers_city ON customers(city)");
        s.execute("CREATE INDEX idx_orders_customer ON orders(customer_id)");
        s.execute("CREATE INDEX idx_items_order ON order_items(order_id)");

        s.execute("BEGIN");
        StringBuilder sb = new StringBuilder("INSERT INTO customers VALUES ");
        for (int i = 1; i <= 200; i++) {
            if (i > 1) sb.append(", ");
            String name = FIRST[rnd.nextInt(FIRST.length)] + " " + LAST[rnd.nextInt(LAST.length)];
            sb.append(String.format("(%d, '%s', '%s', %d, %b)", i, name, CITIES[rnd.nextInt(CITIES.length)], 18 + rnd.nextInt(60), rnd.nextInt(10) == 0));
        }
        s.execute(sb.toString());
        sb = new StringBuilder("INSERT INTO products VALUES ");
        for (int i = 1; i <= 40; i++) {
            if (i > 1) sb.append(", ");
            String cat = CATEGORIES[rnd.nextInt(CATEGORIES.length)];
            sb.append(String.format(java.util.Locale.ROOT, "(%d, '%s item %d', '%s', %.2f)", i, cat, i, cat, 5 + rnd.nextInt(19500) / 100.0));
        }
        s.execute(sb.toString());
        String[] status = {"paid", "shipped", "delivered", "cancelled"};
        int itemId = 1;
        for (int o = 1; o <= 600; o++) {
            s.execute(String.format("INSERT INTO orders VALUES (%d, %d, '2026-%02d-%02d', '%s')", o, 1 + rnd.nextInt(200),
                    1 + rnd.nextInt(12), 1 + rnd.nextInt(28), status[rnd.nextInt(status.length)]));
            int lines = 1 + rnd.nextInt(4);
            for (int l = 0; l < lines; l++) {
                s.execute(String.format("INSERT INTO order_items VALUES (%d, %d, %d, %d)", itemId++, o, 1 + rnd.nextInt(40), 1 + rnd.nextInt(5)));
            }
        }
        s.execute("COMMIT");
        s.execute("ANALYZE");
        return "Loaded demo data: 200 customers, 40 products, 600 orders, " + (itemId - 1) + " order items.";
    }
}

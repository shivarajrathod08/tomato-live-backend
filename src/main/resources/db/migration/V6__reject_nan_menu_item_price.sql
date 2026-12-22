ALTER TABLE menu_items
    DROP CONSTRAINT chk_menu_items_price_non_negative,
    ADD CONSTRAINT chk_menu_items_price_non_negative CHECK (price BETWEEN 0 AND 9999999999.99);

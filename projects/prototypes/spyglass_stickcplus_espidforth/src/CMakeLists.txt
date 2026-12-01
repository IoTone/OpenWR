idf_component_register(
    SRCS main.c ble_console.c display.c glass.c frames.c
    INCLUDE_DIRS "."
    REQUIRES forth esp_timer driver nvs_flash bt esp_partition spi_flash
)

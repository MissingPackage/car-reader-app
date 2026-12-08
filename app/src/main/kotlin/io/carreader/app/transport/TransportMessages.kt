package io.carreader.app.transport

import io.carreader.core.text.MessageSet

/** The texts the phone's transports (Bluetooth, BLE, Wi-Fi) show to people, with their codes. */
object TransportMessages : MessageSet() {
    val NOT_CONNECTED = message("msg_not_connected", "Not connected")

    val BLE_TIMEOUT = message("msg_ble_timeout", "The BLE adapter did not answer (timeout)")
    val BLE_FAILED = message("msg_ble_failed", "BLE connection failed")
    val BLE_FAILED_STATUS = message("msg_ble_failed_status", "BLE connection failed (GATT status {0})")
    val BLE_DISCOVERY_FAILED = message("msg_ble_discovery_failed", "BLE service discovery failed (status {0})")
    val BLE_DISCONNECTED = message("msg_ble_disconnected", "The BLE adapter disconnected")
    val BLE_DISCONNECTED_STATUS = message("msg_ble_disconnected_status", "The BLE adapter disconnected (GATT status {0})")
    val BLE_CLOSED = message("msg_ble_closed", "BLE connection closed")
    val BLE_WRITE_FAILED = message("msg_ble_write_failed", "BLE write failed (status {0})")
    val BLE_NO_UART = message("msg_ble_no_uart", "No serial (UART) service found on this BLE device: is it an OBD adapter?")
    val BLE_CANNOT_OPEN = message("msg_ble_cannot_open", "This phone could not open a BLE connection")
    val BLE_NO_NOTIFICATIONS = message("msg_ble_no_notifications", "Could not enable notifications on the BLE adapter")
    val BLE_NO_SUBSCRIPTION = message("msg_ble_no_subscription", "Could not subscribe to the BLE adapter (status {0})")
    val BLE_SCAN_FAILED = message("msg_ble_scan_failed", "BLE scan failed (error {0})")

    val WIFI_UNREACHABLE = message("msg_wifi_unreachable", "Cannot reach the Wi-Fi adapter at {0} ({1})")
    val WIFI_CLOSED = message("msg_wifi_closed", "The Wi-Fi adapter closed the connection")
    val WIFI_READ_FAILED = message("msg_wifi_read_failed", "Wi-Fi read failed: {0}")
    val WIFI_WRITE_FAILED = message("msg_wifi_write_failed", "Wi-Fi write failed: {0}")

    val BT_FAILED = message("msg_bt_failed", "Bluetooth connection to {0} failed ({1})")
    val BT_CLOSED = message("msg_bt_closed", "The Bluetooth adapter closed the connection")
    val BT_READ_FAILED = message("msg_bt_read_failed", "Bluetooth read failed: {0}")
    val BT_WRITE_FAILED = message("msg_bt_write_failed", "Bluetooth write failed: {0}")
    val BT_UNAVAILABLE = message("msg_bt_unavailable", "Bluetooth is not available on this phone")
    val BT_PERMISSION = message("msg_bt_permission", "Bluetooth permission missing: allow it in the app settings")

    /** The demo session's unit that never answers. */
    val DEMO_NO_RESPONSE = message("msg_demo_no_response", "No response (timeout)")
}

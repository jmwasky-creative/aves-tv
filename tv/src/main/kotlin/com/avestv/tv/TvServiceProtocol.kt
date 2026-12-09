package com.avestv.tv

object TvServiceProtocol {
    const val MSG_REGISTER_CLIENT = 1
    const val MSG_UNREGISTER_CLIENT = 2
    const val MSG_STATE_UPDATE = 3
    const val MSG_SET_DEVICE_NAME = 4
    const val MSG_SET_AUTO_START = 5
    const val MSG_SET_KEEP_ALIVE = 6
    const val MSG_REQUEST_LOGS = 7
    const val MSG_LOGS_UPDATE = 8
    const val MSG_CLEAR_LOGS = 9
    const val MSG_RECORD_LOG = 10

    const val KEY_RUNNING = "running"
    const val KEY_DEVICE_NAME = "deviceName"
    const val KEY_LOCAL_IPS = "localIps"
    const val KEY_HTTP_PORT = "httpPort"
    const val KEY_ALBUM_COUNT = "albumCount"
    const val KEY_TOTAL_PHOTOS = "totalPhotos"
    const val KEY_ALBUM_NAMES = "albumNames"
    const val KEY_ALBUM_COUNTS = "albumCounts"
    const val KEY_FREE_BYTES = "freeBytes"
    const val KEY_LAST_EVENT = "lastEvent"
    const val KEY_AUTO_START = "autoStart"
    const val KEY_KEEP_ALIVE = "keepAlive"
    const val KEY_USB_CONNECTED = "usbConnected"
    const val KEY_USB_STATUS_TEXT = "usbStatusText"
    const val KEY_LOGS_TEXT = "logsText"
    const val KEY_LOGS_ACTIVE = "logsActive"
    const val KEY_LOG_LEVEL = "logLevel"
    const val KEY_LOG_TAG = "logTag"
    const val KEY_LOG_MESSAGE = "logMessage"
}

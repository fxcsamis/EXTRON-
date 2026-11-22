package com.jarvis.assistant.shizuku.server

import rikka.shizuku.ShizukuApiConstants

/**
 * Protocol and system identifiers preserved directly from Shizuku's official implementation
 * so external Shizuku clients and Android's API_V23 permission system remain 100% compatible.
 */
object ServerConstants {
    const val MANAGER_APP_NOT_FOUND = 50
    const val PERMISSION = "moe.shizuku.manager.permission.API_V23"
    const val MANAGER_APPLICATION_ID = "moe.shizuku.privileged.api"
    const val REQUEST_PERMISSION_ACTION = "$MANAGER_APPLICATION_ID.intent.action.REQUEST_PERMISSION"
    const val ARKITAK_REQUEST_PERMISSION_ACTION = "com.arkitak.assistant.shizuku.REQUEST_PERMISSION"
    const val ARKITAK_PERMISSION_EVENT_ACTION = "com.arkitak.assistant.shizuku.PERMISSION_EVENT"
    const val ARKITAK_BINDER_ACTION = "com.arkitak.assistant.shizuku.BINDER_DELIVERED"
    const val BINDER_TRANSACTION_getApplications = 10001
    const val BINDER_TRANSACTION_transact = ShizukuApiConstants.BINDER_TRANSACTION_transact
    const val EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER"
    const val SERVER_NICE_NAME = "shizuku_server"
    const val SERVER_VERSION = ShizukuApiConstants.SERVER_VERSION
    const val SERVER_PATCH_VERSION = ShizukuApiConstants.SERVER_PATCH_VERSION

    const val FLAG_ALLOWED = 1 shl 1
    const val FLAG_DENIED = 1 shl 2
    const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED

    const val CONFIG_FILE_PATH = "/data/local/tmp/arkitak_shizuku_config.json"
    const val SERVER_LOG_PATH = "/data/local/tmp/arkitak_shizuku.log"
}

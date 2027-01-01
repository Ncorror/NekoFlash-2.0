package ru.forum.adbfastboottool

internal val SideloadPackage.Problem.label: Int get() = when (this) {
    SideloadPackage.Problem.NAME -> R.string.layout_sideload_zip_required
    SideloadPackage.Problem.EMPTY -> R.string.layout_sideload_empty_zip
    SideloadPackage.Problem.INVALID -> R.string.sideload_zip_invalid
    SideloadPackage.Problem.APK -> R.string.sideload_zip_is_apk
    SideloadPackage.Problem.NOT_UPDATE -> R.string.sideload_zip_not_update
    SideloadPackage.Problem.CHANGED -> R.string.sideload_zip_changed
    SideloadPackage.Problem.UNREADABLE -> R.string.rev12_sideload_saf_unsupported
}

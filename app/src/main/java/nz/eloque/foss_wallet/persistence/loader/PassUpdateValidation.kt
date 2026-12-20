package nz.eloque.foss_wallet.persistence.loader

import nz.eloque.foss_wallet.model.Pass

object PassUpdateLimits {
    /** A pass package with several high-resolution images and localizations still fits comfortably. */
    const val MAX_DOWNLOAD_BYTES = 10L * 1024 * 1024

    /** Allows large uncompressed pass images while keeping decompression bombs bounded. */
    const val MAX_EXPANDED_BYTES = 32L * 1024 * 1024

    /** Covers images in many localizations and twice the usual resolutions with room to spare. */
    const val MAX_ARCHIVE_ENTRIES = 512
}

data class PassLoadLimits(
    val maxExpandedBytes: Long,
    val maxEntries: Int,
    val maxArchiveBytes: Long = Long.MAX_VALUE,
) {
    init {
        require(maxArchiveBytes >= 0)
        require(maxExpandedBytes >= 0)
        require(maxEntries >= 0)
    }

    companion object {
        val UPDATE =
            PassLoadLimits(
                maxExpandedBytes = PassUpdateLimits.MAX_EXPANDED_BYTES,
                maxEntries = PassUpdateLimits.MAX_ARCHIVE_ENTRIES,
                maxArchiveBytes = PassUpdateLimits.MAX_DOWNLOAD_BYTES,
            )
    }
}

object PassUpdateValidation {
    @Throws(InvalidPassException::class)
    fun requireMatchingIdentity(
        expected: Pass,
        downloaded: Pass,
    ) {
        val downloadedType = downloaded.passTypeIdentifier
        if (
            downloadedType == null ||
            downloadedType != expected.passTypeIdentifier ||
            downloaded.serialNumber != expected.serialNumber
        ) {
            throw InvalidPassException()
        }
    }
}

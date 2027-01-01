package android.net

import android.os.Parcel

/**
 * Minimal JVM unit-test [Uri] implementation for verifying `MediaItem.localConfiguration?.uri` vs
 * `MediaItem.requestMetadata.mediaUri` without Robolectric.
 */
internal class StubUri(private val raw: String) : Uri() {
    override fun isHierarchical(): Boolean = true

    override fun isRelative(): Boolean = false

    override fun getScheme(): String? =
        raw.substringBefore(':', missingDelimiterValue = "").ifBlank { null }

    override fun getSchemeSpecificPart(): String =
        raw.substringAfter(':', missingDelimiterValue = raw)

    override fun getEncodedSchemeSpecificPart(): String = getSchemeSpecificPart()

    override fun getAuthority(): String? = null

    override fun getEncodedAuthority(): String? = null

    override fun getUserInfo(): String? = null

    override fun getEncodedUserInfo(): String? = null

    override fun getHost(): String? = null

    override fun getPort(): Int = -1

    override fun getPath(): String = raw

    override fun getEncodedPath(): String = raw

    override fun getQuery(): String? = null

    override fun getEncodedQuery(): String? = null

    override fun getFragment(): String? = null

    override fun getEncodedFragment(): String? = null

    override fun getPathSegments(): MutableList<String> = mutableListOf(raw)

    override fun getLastPathSegment(): String = raw.substringAfterLast('/')

    override fun buildUpon(): Builder = throw UnsupportedOperationException("Not used in StubUri")

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) = Unit

    override fun toString(): String = raw

    override fun equals(other: Any?): Boolean = other is StubUri && raw == other.raw

    override fun hashCode(): Int = raw.hashCode()
}

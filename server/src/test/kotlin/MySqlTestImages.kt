package ch.nokillswit

/**
 * The MySQL and MariaDB images the tests start, by digest like nothing else is in a test that pulls an image: what the tests read is
 * what the server of that digest says. A digest is the multi-arch index of the tag in its comment, from
 * `docker buildx imagetools inspect <image>:<tag>`; move tag and digest together by hand (Dependabot does not read Kotlin).
 */
object MySqlTestImages {
    /** `mysql:8.4` (LTS, supported to April 2032). */
    const val MYSQL_8_4 = "mysql@sha256:2eefa37102820b382a2655dd5f0d3c237dc9e7101881cf8606f0552b134676ac"

    /** `mysql:9.7` (LTS, supported to April 2034): the one that has no `mysql_native_password` at all. */
    const val MYSQL_9_7 = "mysql@sha256:2649e23cc0ddb47550b1d4159662390e43a2326a190ae40365479ef94bded9c0"

    /** `mysql:26.10` (the innovation release, which MySQL numbers by year and month since 2026). */
    const val MYSQL_26_10 = "mysql@sha256:b2d806b60b499a55279a781a292f057263190c4a769e81cd18af013b31ebee92"

    /** `mariadb:10.11` (LTS, supported to February 2028). */
    const val MARIADB_10_11 = "mariadb@sha256:c337adf7a93246ddfda55015e45c8c7a0c7cb04674e4fcde7f8c471dd4f1cf71"

    /** `mariadb:11.4` (LTS, supported to May 2029). */
    const val MARIADB_11_4 = "mariadb@sha256:a106fece95d9c406df814614fb6c7922df0687a04b38810c794223e12758eca0"

    /** `mariadb:11.8` (LTS, supported to June 2028). */
    const val MARIADB_11_8 = "mariadb@sha256:2b25eed044d8a905fc485627cd479a424b44561ae5f5a39b63cc3e89edbb20d8"

    /** `mariadb:12.3` (LTS, supported to June 2029). */
    const val MARIADB_12_3 = "mariadb@sha256:b34e1f2b9d369e43e98f3345357ad009bbbe05ccba97c83f1ee616b6f614d021"

    /** `mariadb:13.1` (a rolling release, supported to March 2027). */
    const val MARIADB_13_1 = "mariadb@sha256:396c449ce655b679f6abca2ecbcf7c2dfe1df233b3f22d83f2db17d5fcd1006c"

    /** What the ordinary suite starts: `-Dmysql.image=…` and `-Dmariadb.image=…` (passed on by `server/build.gradle.kts`) change it. */
    val MYSQL: String = System.getProperty("mysql.image") ?: MYSQL_8_4
    val MARIADB: String = System.getProperty("mariadb.image") ?: MARIADB_11_8

    /**
     * One server of the matrix of `MySqlVersionsTest`. [nativePlugin]: the server still has `mysql_native_password`. [vector]: it has the
     * `VECTOR` type (MySQL 9.0, MariaDB 11.7).
     */
    data class Version(
        val label: String,
        val image: String,
        val mariaDb: Boolean,
        val nativePlugin: Boolean = true,
        val vector: Boolean = false,
    ) {
        override fun toString() = label
    }

    /** Every version still supported upstream in December 2026 (MySQL 8.0 and MariaDB 10.6 ended in 2026, the other releases before). */
    val VERSIONS = listOf(
        Version("MySQL 8.4", MYSQL_8_4, mariaDb = false),
        Version("MySQL 9.7", MYSQL_9_7, mariaDb = false, nativePlugin = false, vector = true),
        Version("MySQL 26.10", MYSQL_26_10, mariaDb = false, nativePlugin = false, vector = true),
        Version("MariaDB 10.11", MARIADB_10_11, mariaDb = true),
        Version("MariaDB 11.4", MARIADB_11_4, mariaDb = true),
        Version("MariaDB 11.8", MARIADB_11_8, mariaDb = true, vector = true),
        Version("MariaDB 12.3", MARIADB_12_3, mariaDb = true, vector = true),
        Version("MariaDB 13.1", MARIADB_13_1, mariaDb = true, vector = true),
    )
}

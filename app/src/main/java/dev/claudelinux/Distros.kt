package dev.claudelinux

/**
 * The Linux distributions the app can install (ported from Taixu's DistributionCatalog).
 *
 * Source kinds:
 *  - OCI image from Docker Hub (arm64 layer set, SHA-256 verified per layer)
 *  - a plain rootfs tarball (Alpine minirootfs, Ubuntu Base, Debian image, Arch Linux ARM)
 */
object Distros {
    class Spec(
        val id: String,
        val label: String,
        val version: String,
        val pm: String,            // apk | apt | pacman | dnf | zypper
        val approxMb: Int,
        val oci: String?,          // OCI reference, e.g. "fedora:latest", or null when a tarball is used
        val note: String
    ) {
        val info: String get() = "$label $version: ${note} (about $approxMb MB). Package manager: $pm."
    }

    val ALL: List<Spec> = listOf(
        Spec("alpine", "Alpine", "latest", "apk", 150, null, "smallest and fastest to install, musl instead of glibc"),
        Spec("debian", "Debian", "stable", "apt", 400, null, "real glibc Linux with apt"),
        Spec("ubuntu", "Ubuntu", "24.04 LTS", "apt", 500, null, "real glibc Linux with apt"),
        Spec("kali", "Kali Linux", "rolling", "apt", 900, "kalilinux/kali-rolling:latest", "Debian-based, security tooling available through apt"),
        Spec("arch", "Arch Linux", "ARM rolling", "pacman", 700, null, "Arch Linux ARM rolling release with pacman"),
        Spec("fedora", "Fedora", "latest", "dnf", 600, "fedora:latest", "RPM based, current packages with dnf"),
        Spec("almalinux", "AlmaLinux", "9", "dnf", 600, "almalinux:9", "RHEL-compatible, stable"),
        Spec("rocky", "Rocky Linux", "9", "dnf", 600, "rockylinux/rockylinux:9", "RHEL-compatible, stable"),
        Spec("opensuse", "openSUSE", "Tumbleweed", "zypper", 700, "opensuse/tumbleweed:latest", "rolling release with zypper"),
        Spec("manjaro", "Manjaro", "rolling", "pacman", 900, "manjarolinux/base:latest", "Arch-based, pacman")
    )

    fun spec(id: String): Spec = ALL.firstOrNull { it.id == id } ?: ALL.first()
    fun known(id: String) = ALL.any { it.id == id }

    /** Asset name of the one-time installer that runs inside the guest. */
    fun bootstrapAsset(id: String): String = when (spec(id).pm) {
        "apk" -> "bootstrap.sh"
        "apt" -> "bootstrap-apt.sh"
        else -> "bootstrap-multi.sh"
    }

    /** Short install hint shown to the user (and written into the guest for Claude's benefit). */
    fun installHint(id: String): String = when (spec(id).pm) {
        "apk" -> "apk add <package>"
        "apt" -> "apt-get install -y <package>"
        "pacman" -> "pacman -S --noconfirm <package>"
        "dnf" -> "dnf install -y <package>"
        "zypper" -> "zypper --non-interactive install <package>"
        else -> "apt-get install -y <package>"
    }
}

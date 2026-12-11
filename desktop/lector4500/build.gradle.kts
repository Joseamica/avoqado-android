// El protocolo del lector de huellas U.are.U 4500, aparte del POS: deriva de libfprint (LGPL-2.1, ver LICENCIA.md).
plugins {
    kotlin("jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    // usb4java trae la libusb de 7 sistemas; el POS sólo corre en Windows de 64 bits.
    implementation("org.usb4java:usb4java:1.3.0") { exclude(group = "org.usb4java", module = "libusb4java") }
    runtimeOnly("org.usb4java:libusb4java:1.3.0:win32-x86-64")
    testImplementation(kotlin("test-junit"))
}

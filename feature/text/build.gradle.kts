plugins {
    id("clipra.android.feature")
    id("clipra.hilt")
    id("clipra.android.screenshots")
}

android {
    namespace = "tech.idct.clipra.feature.text"
}

dependencies {
    implementation(project(":core:data"))
    implementation(project(":core:engine"))
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // The view model test builds TextTemplateRepository on a real DataStore (#335).
    testImplementation(libs.androidx.datastore.preferences)
}

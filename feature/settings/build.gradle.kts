plugins {
    id("clipra.android.feature")
    id("clipra.hilt")
    id("clipra.android.screenshots")
}

android {
    namespace = "tech.idct.clipra.feature.settings"
}

dependencies {
    implementation(project(":core:data"))
    implementation(project(":core:engine"))
    implementation(project(":core:models"))
    implementation(project(":monetization"))
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    // Clipra's own language (#337), kept by AppCompatDelegate.
    implementation(libs.androidx.appcompat)

    // The view model's test builds the real stores and ModelManager, which reads WorkManager.
    testImplementation(libs.androidx.datastore.preferences)
    testImplementation(libs.androidx.work.testing)
}

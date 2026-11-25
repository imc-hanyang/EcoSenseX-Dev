# HealthRecordEncoder serialises Health Connect records by reflection: it reads public getters
# by name, and recognises unit types by their class name and package. R8 must not rename or
# strip them, or released builds upload records with missing or garbled fields.
-keep class androidx.health.connect.client.records.** { public *; }
-keep class androidx.health.connect.client.units.** { public *; }

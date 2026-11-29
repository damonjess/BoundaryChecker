package com.example.boundarychecker

import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

class OsgbConverterTest {

    @Test
    fun lakesideParkwayScunthorpe() {
        // 53.56464, -0.61627 is Lakeside Parkway, Scunthorpe. Cross-checked
        // against PROJ (cs2cs EPSG:4326 -> EPSG:27700): 491744.2, 408448.5.
        val (easting, northing) = OsgbConverter.latLonToOsgb(53.56464, -0.61627)
        assertTrue("easting $easting", abs(easting - 491744) <= 1)
        assertTrue("northing $northing", abs(northing - 408449) <= 1)
    }

    @Test
    fun greenwichObservatory() {
        // Known grid reference for the Royal Observatory: TQ 38883 77320.
        val (easting, northing) = OsgbConverter.latLonToOsgb(51.4778, -0.0015)
        assertTrue("easting $easting", abs(easting - 538883) <= 1)
        assertTrue("northing $northing", abs(northing - 177320) <= 1)
    }
}

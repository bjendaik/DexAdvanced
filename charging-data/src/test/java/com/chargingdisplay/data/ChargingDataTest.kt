package com.chargingdisplay.data
import org.junit.Assert.*
import org.junit.Test
class ChargingDataTest {
 @Test fun calculatesWatts() {
   assertEquals(8.0, powerAtBatteryWatts(4000, 2_000_000), 0.000001)
   assertEquals(0.04, powerAtBatteryWatts(4000, 10_000), 0.000001)
   assertTrue(isLowChargingPower(4000, 10_000))
   assertFalse(isLowChargingPower(4000, 2_000_000))
   assertFalse(isLowChargingPower(null, 100))
 }
 @Test fun counterWindowAndGap() {
   val e=ChargeCounterEstimator()
   assertNull(e.observe(1000000,0).currentUa)
   assertNull(e.observe(1001000,10000).currentUa)
   assertNull(e.observe(1002000,20000).currentUa)
   assertEquals(360000L,e.observe(1003000,30000).currentUa)
   assertNull(e.observe(1004000,50000).currentUa)
 }
 @Test fun unknownDataNotInvented() {
   val s=ChargingSample(null,null,null,"Unavailable",null,false)
   assertEquals("— W",s.wattText)
   assertFalse(s.isTest)
 }
}

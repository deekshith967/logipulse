package com.deekshith.logipulse.shipment;

/**
 * No shipment with this ref for the authenticated tenant. Thrown identically whether the ref does
 * not exist at all or belongs to another tenant, so existence is never revealed.
 */
public class ShipmentNotFoundException extends RuntimeException {

	public ShipmentNotFoundException() {
		super("Shipment not found.");
	}

}

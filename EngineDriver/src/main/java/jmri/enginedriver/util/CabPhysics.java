package jmri.enginedriver.util;

import jmri.enginedriver.type.direction_type;

/**
 * Traction and braking model of the cab desk screen. Plain Java, no Android dependency.
 * <p>
 * The brake and traction levers are spring-return: +1 raises the level, -1 lowers it,
 * 0 (neutral) holds it. The inertia values are the time, in seconds, to go from stop to
 * maximum speed at full traction, and from maximum speed to stop at full brake.
 */
public class CabPhysics {
    /** Seconds needed to move a level from 0 to 100% while a lever is held. */
    public static final double LEVER_TRAVEL_SECONDS = 3;

    private double accelerationInertia = 30;
    private double brakingInertia = 15;
    private double maxSpeed = 126;

    private double speed = 0;
    private double traction = 0;   // 0..1
    private double brake = 0;      // 0..1
    private int tractionLever = 0; // -1, 0, +1
    private int brakeLever = 0;    // -1, 0, +1
    private int direction = direction_type.NEUTRAL;
    private int travelDirection = direction_type.FORWARD; // way the train is rolling

    public void setInertia(double accelerationSeconds, double brakingSeconds) {
        accelerationInertia = Math.max(1, accelerationSeconds);
        brakingInertia = Math.max(1, brakingSeconds);
    }

    public void setMaxSpeed(double newMaxSpeed) {
        maxSpeed = Math.max(1, newMaxSpeed);
    }

    /** Take over a train already in this state; levers and levels are reset. */
    public void reset(double currentSpeed, int currentDirection) {
        speed = Math.max(0, currentSpeed);
        direction = (speed > 0) ? currentDirection : direction_type.NEUTRAL;
        if (currentDirection != direction_type.NEUTRAL) travelDirection = currentDirection;
        traction = 0;
        brake = 0;
        releaseLevers();
    }

    public void setTractionLever(int position) {
        tractionLever = Integer.signum(position);
    }

    public void setBrakeLever(int position) {
        brakeLever = Integer.signum(position);
    }

    public void releaseLevers() {
        tractionLever = 0;
        brakeLever = 0;
    }

    /**
     * Move the reverser. Neutral is always accepted. Forward and reverse are refused while
     * the train is still rolling the other way.
     */
    public boolean setDirection(int newDirection) {
        if (newDirection != direction_type.NEUTRAL) {
            if (speed > 0 && newDirection != travelDirection) return false;
            travelDirection = newDirection;
        } else {
            traction = 0;
        }
        direction = newDirection;
        return true;
    }

    /** Emergency stop: speed 0, no traction, full brake. */
    public void emergencyStop() {
        speed = 0;
        traction = 0;
        brake = 1;
        releaseLevers();
    }

    public void step(double seconds) {
        double leverMove = seconds / LEVER_TRAVEL_SECONDS;
        brake = clamp(brake + brakeLever * leverMove, 1);
        traction = clamp(traction + tractionLever * leverMove, 1);
        // any brake application cuts the traction, as does a reverser in neutral
        if (brake > 0 || direction == direction_type.NEUTRAL) traction = 0;

        double change = traction / accelerationInertia - brake / brakingInertia;
        speed = clamp(speed + change * maxSpeed * seconds, maxSpeed);
    }

    private static double clamp(double value, double max) {
        if (value < 1e-9) return 0;
        return Math.min(value, max);
    }

    public double getSpeed() { return speed; }

    /** Speed step to send to the command station. Zero only when the train is really stopped. */
    public int getSpeedStep() { return (int) Math.ceil(speed - 1e-6); }

    public double getTraction() { return traction; }

    public double getBrake() { return brake; }

    public int getTractionLever() { return tractionLever; }

    public int getBrakeLever() { return brakeLever; }

    public int getDirection() { return direction; }
}

package top.ceroxe.luminaengine.bridge;

import top.ceroxe.luminaengine.RenderSettings;

/** Preserve phase across speed changes, including pause/resume. Accessed on the render thread. */
enum WeatherClock {
    CLOUD(RenderSettings.CLOUD_SPEED), PLANTS(RenderSettings.WIND_SPEED);

    private final RenderSettings speed;
    private double origin, offset, rate = 1;

    WeatherClock(RenderSettings speed) { this.speed = speed; }

    double time(double tick) {
        double next = speed.factor();
        if (rate != next) {
            offset += (tick - origin) * rate;
            origin = tick;
            rate = next;
        }
        return offset + (tick - origin) * rate;
    }
}

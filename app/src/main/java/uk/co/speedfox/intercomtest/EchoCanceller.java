package uk.co.speedfox.intercomtest;

/**
 * Программный эхокомпенсатор (NLMS) для режима полного дуплекса.
 *
 * В микрофон планшета попадает звук его же динамика; фильтр оценивает эту
 * копию по опорному сигналу (то, что отправляется в AudioTrack) и вычитает её.
 * Устройство слабое, аппаратного AEC нет, поэтому фильтр прямой, во временной
 * области: 1024 отсчёта при 8 кГц ≈ 128 мс, чего хватает на задержку тракта.
 *
 * Отдельная осторожность — двойной разговор: когда говорит пользователь,
 * адаптацию замораживаем, иначе фильтр «разучится» и вернёт эхо.
 */
final class EchoCanceller {

    private static final int TAPS = 1024;
    private static final int RING = 2048; // степень двойки, >= TAPS*2
    private static final int MASK = RING - 1;

    private static final float MU = 0.2f;
    private static final float LEAK = 0.9995f;
    /** Порог детектора двойного разговора относительно пика опоры. */
    private static final float DTD_FACTOR = 3.0f;
    private static final float DTD_FLOOR = 2500f;
    /** Ниже этого уровня опоры адаптировать нечему. */
    private static final float REF_FLOOR = 150f;

    private final float[] weights = new float[TAPS];
    private final float[] refRing = new float[RING];
    private final short[] refSamples = new short[RING];

    private int xPos;       // позиция последнего опорного отсчёта в кольце
    private int refWrite;   // куда писать следующий входной отсчёт
    private long written;   // всего опорных отсчётов принято
    private long cursor;    // сколько отсчётов микрофона уже обработано
    private boolean cursorReady;
    private float energy;   // энергия окна опоры
    private float refPeak;  // сглаженный пик опоры для DTD
    private int lastErleDb;
    private int lastAdaptCount;

    /** Кладёт принятый с панели PCM в кольцо опоры. */
    synchronized void pushReference(short[] data, int count) {
        if (count <= 0) {
            return;
        }
        int peak = 0;
        for (int i = 0; i < count; i++) {
            short sample = data[i];
            refSamples[refWrite] = sample;
            refWrite = (refWrite + 1) & MASK;
            int amplitude = Math.abs((int) sample);
            if (amplitude > peak) {
                peak = amplitude;
            }
        }
        written += count;
        refPeak = Math.max(peak, refPeak * 0.9f);
    }

    /**
     * Вычитает оценку эха из микрофонного сигнала на месте.
     *
     * @param mic   PCM16 моно
     * @param count число отсчётов
     */
    synchronized void cancel(short[] mic, int count) {
        if (!cursorReady) {
            cursor = written;
            cursorReady = true;
        }
        double beforeSq = 0;
        double afterSq = 0;
        int adapted = 0;
        for (int i = 0; i < count; i++) {
            long index = cursor + i;
            if (index >= written) {
                index = written - 1;
            }
            float ref = index >= 0 ? refSamples[(int) (index & MASK)] : 0f;

            xPos = (xPos + 1) & MASK;
            refRing[xPos] = ref;
            energy += ref * ref;
            float oldest = refRing[(xPos - TAPS) & MASK];
            energy -= oldest * oldest;
            if (energy < 1f) {
                energy = 1f;
            }

            float echo = 0f;
            int p = xPos;
            for (int k = 0; k < TAPS; k++) {
                echo += weights[k] * refRing[(p - k) & MASK];
            }

            int micSample = mic[i];
            float error = micSample - echo;
            beforeSq += (double) micSample * micSample;
            int amplitude = Math.abs(micSample);
            boolean doubleTalk = amplitude > DTD_FACTOR * refPeak + DTD_FLOOR
                    || refPeak < REF_FLOOR;
            if (!doubleTalk) {
                float gain = MU * error / energy;
                p = xPos;
                for (int k = 0; k < TAPS; k++) {
                    weights[k] = weights[k] * LEAK + gain * refRing[(p - k) & MASK];
                }
                adapted++;
            }

            int out = Math.round(error);
            if (out > 32767) {
                out = 32767;
            } else if (out < -32768) {
                out = -32768;
            }
            mic[i] = (short) out;
            afterSq += (double) out * out;
        }
        cursor += count;
        lastErleDb = (int) Math.round(10.0 * Math.log10((beforeSq + 1.0) / (afterSq + 1.0)));
        lastAdaptCount = adapted;
    }

    int lastErleDb() {
        return lastErleDb;
    }

    int lastAdaptPercent() {
        return lastAdaptCount;
    }
}

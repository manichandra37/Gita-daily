package app.gitadaily;

/** Writes a simple explanation of a verse in a language. Swapped for a fake in tests. */
public interface Explainer {
    record Result(String body, String model) {}

    /** Thrown when the model declines to explain this verse. */
    class Refused extends RuntimeException {
        public Refused() { super("refused"); }
    }

    boolean configured();

    Result explain(Verses.Verse verse, String languageName);
}

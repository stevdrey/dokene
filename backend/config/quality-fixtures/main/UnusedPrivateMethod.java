package fixtures;

/** One private method that is called and one that is not. */
class UnusedPrivateMethod {

    int answer() {
        return used();
    }

    private int used() {
        return 42;
    }

    private int unused() {
        return 41;
    }
}

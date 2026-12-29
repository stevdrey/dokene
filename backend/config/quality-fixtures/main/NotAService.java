package fixtures;

/** Neither in a domain or application package nor annotated as a service, so its helper is not reported. */
class NotAService {

    int call() {
        return keptOutsideServices();
    }

    private static int keptOutsideServices() {
        return 1;
    }
}

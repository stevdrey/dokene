package fixtures;

import org.springframework.stereotype.Service;

/** A service by its annotation, outside the domain and application packages. */
@Service
class AnnotatedService {

    int call() {
        return reportedInAnnotatedService();
    }

    private static int reportedInAnnotatedService() {
        return 1;
    }
}

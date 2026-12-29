package io.github.stevdrey.dokene.quality.pmd;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import net.sourceforge.pmd.lang.java.ast.ASTAnonymousClassDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTClassDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTConstructorDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTExplicitConstructorInvocation;
import net.sourceforge.pmd.lang.java.ast.ASTFieldDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTInitializer;
import net.sourceforge.pmd.lang.java.ast.ASTMethodCall;
import net.sourceforge.pmd.lang.java.ast.ASTMethodDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTMethodReference;
import net.sourceforge.pmd.lang.java.ast.ASTTypeDeclaration;
import net.sourceforge.pmd.lang.java.ast.InvocationNode;
import net.sourceforge.pmd.lang.java.ast.JModifier;
import net.sourceforge.pmd.lang.java.ast.JavaComment;
import net.sourceforge.pmd.lang.java.ast.JavaNode;
import net.sourceforge.pmd.lang.java.ast.MethodUsage;
import net.sourceforge.pmd.lang.java.ast.TypeNode;
import net.sourceforge.pmd.lang.java.rule.AbstractJavaRulechainRule;
import net.sourceforge.pmd.lang.java.symbols.JTypeDeclSymbol;
import net.sourceforge.pmd.lang.java.types.JTypeMirror;
import net.sourceforge.pmd.lang.java.types.OverloadSelectionResult;
import net.sourceforge.pmd.lang.java.types.TypeOps;

/**
 * Reports a private static method of a domain or application service that is used only where an instance of its class is
 * available, so nothing requires it to be static (issue 531).
 *
 * <p>A private method can only be used in its own source file, so the file holds every use. If one use that may mean the
 * method cannot be resolved, the method is not reported.
 */
public class PrivateStaticServiceHelperRule extends AbstractJavaRulechainRule {

    private static final List<String> SERVICE_PACKAGES = List.of("domain", "application");
    private static final String SERVICE_ANNOTATION = "org.springframework.stereotype.Service";
    private static final Pattern REASON = Pattern.compile("^\\s*Static because\\s.*\\p{L}{2}.*");

    public PrivateStaticServiceHelperRule() {
        super(ASTMethodDeclaration.class);
    }

    @Override
    public Object visit(ASTMethodDeclaration method, Object data) {
        if (method.hasModifiers(JModifier.PRIVATE, JModifier.STATIC)
                && method.getEnclosingType() instanceof ASTClassDeclaration owner
                && isService(owner) && !isFactoryOf(owner, method) && !hasReason(method)
                && isUsedOnlyWithInstance(method, owner)) {
            // PMD's own suppressions carry no mandatory reason, so they do not apply: the comment is the only way out.
            asCtx(data).addViolationNoSuppress(method, method.getAstInfo(), getMessage(),
                    method.getName(), owner.getSimpleName());
        }
        return data;
    }

    private boolean isService(ASTClassDeclaration type) {
        return !type.isInterface()
                && (Arrays.stream(type.getPackageName().split("\\.")).anyMatch(SERVICE_PACKAGES::contains)
                || type.isAnnotationPresent(SERVICE_ANNOTATION));
    }

    private boolean isFactoryOf(ASTClassDeclaration owner, ASTMethodDeclaration method) {
        JTypeDeclSymbol result = method.getResultTypeNode().getTypeMirror().getSymbol();
        return owner.getSymbol().equals(result);
    }

    private boolean hasReason(ASTMethodDeclaration method) {
        JavaNode previous = method.getPreviousSibling();
        // A comment that trails the previous member belongs to that member.
        int previousLine = previous == null ? 0 : previous.getEndLine();
        return JavaComment.getLeadingComments(method)
                .filter(comment -> comment.getReportLocation().getStartLine() > previousLine)
                .anyMatch(this::statesReason);
    }

    private boolean statesReason(JavaComment comment) {
        for (CharSequence line : comment.getFilteredLines()) {
            if (REASON.matcher(line).matches()) {
                return true;
            }
        }
        return false;
    }

    private boolean isUsedOnlyWithInstance(ASTMethodDeclaration method, ASTClassDeclaration owner) {
        boolean used = false;
        for (MethodUsage usage : usagesNamed(method)) {
            if (!isResolved(usage)) {
                return false;
            }
            if (!method.getSymbol().equals(usage.getOverloadSelectionInfo().getMethodType().getSymbol())) {
                continue;
            }
            // Recursion does not count as a use, but it can need the method to be static, for example in a local record.
            boolean recursive = usage.ancestors().any(ancestor -> ancestor == method);
            if (!hasInstanceOf(owner, usage, recursive ? method : owner)) {
                return false;
            }
            used |= !recursive;
        }
        return used;
    }

    private List<MethodUsage> usagesNamed(ASTMethodDeclaration method) {
        return method.getRoot().descendants().crossFindBoundaries()
                .filterIs(MethodUsage.class)
                .filter(usage -> method.getName().equals(usage.getMethodName()))
                .toList();
    }

    /**
     * Whether PMD knows which method is meant. For an argument of unknown type it picks the most specific overload and
     * gives the argument the type of that parameter, so the parts of the argument are checked, not only its type.
     */
    private boolean isResolved(MethodUsage usage) {
        OverloadSelectionResult selection = usage.getOverloadSelectionInfo();
        if (selection.isFailed() || selection.getMethodType().getSymbol().isUnresolved()
                || usage.ancestors(ASTTypeDeclaration.class).any(this::hasUnknownSupertype)) {
            return false;
        }
        return switch (usage) {
            case ASTMethodCall call -> call.getArguments().descendants().crossFindBoundaries().none(this::isUnresolved);
            case ASTMethodReference reference -> reference.getFunctionalMethod().getFormalParameters().stream()
                    .noneMatch(this::isUnresolvedType);
            default -> false;
        };
    }

    /** An unknown supertype may declare a method that fits the use better. */
    private boolean hasUnknownSupertype(ASTTypeDeclaration type) {
        return type.getTypeMirror().getSuperTypeSet().stream().anyMatch(this::isUnresolvedType);
    }

    private boolean isUnresolved(JavaNode part) {
        return part instanceof TypeNode typed && isUnresolvedType(typed.getTypeMirror())
                || part instanceof InvocationNode invocation && invocation.getOverloadSelectionInfo().isFailed();
    }

    private boolean isUnresolvedType(JTypeMirror type) {
        return TypeOps.isUnresolved(type) || TypeOps.hasUnresolvedSymbolOrArray(type);
    }

    /**
     * Whether code at this place could call an instance method of the owner without naming an object, if it can directly
     * inside the boundary.
     */
    private boolean hasInstanceOf(ASTClassDeclaration owner, JavaNode place, JavaNode boundary) {
        for (JavaNode node = place; node != boundary; node = node.getParent()) {
            boolean isStatic = switch (node) {
                case null -> true;
                // PMD calls it static inside a static method, but what matters is where it is declared.
                case ASTAnonymousClassDeclaration anonymous -> false;
                case ASTTypeDeclaration type -> type.isStatic();
                case ASTMethodDeclaration method -> method.isStatic();
                case ASTFieldDeclaration field -> field.isStatic();
                case ASTInitializer initializer -> initializer.isStatic();
                case ASTConstructorDeclaration constructor ->
                        constructor.getEnclosingType() == owner && precedesConstruction(constructor, place);
                default -> false;
            };
            if (isStatic) {
                return false;
            }
        }
        return true;
    }

    /** Up to and including the arguments of {@code this(...)} or {@code super(...)}, the object cannot be used. */
    private boolean precedesConstruction(ASTConstructorDeclaration constructor, JavaNode place) {
        ASTExplicitConstructorInvocation invocation =
                constructor.getBody().children(ASTExplicitConstructorInvocation.class).first();
        return invocation != null && place.getTextRegion().getStartOffset() < invocation.getTextRegion().getEndOffset();
    }
}

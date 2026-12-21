import com.singularity.build.testing.TestMemoryBudget
import com.singularity.build.testing.TestRunEvents
import com.singularity.build.testing.TestVerification

val budget = TestMemoryBudget.read(project)
extensions.add("singTestMemoryBudget", budget)
apply<TestRunEvents.Registration>()
extensions.add("singTestVerification", TestVerification(project, budget))
allprojects {
    pluginManager.apply("sing.test-conventions")
}

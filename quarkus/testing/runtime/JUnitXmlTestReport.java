package com.clementguillot.quarkifier.testing.runtime;

import io.quarkus.dev.testing.results.TestClassResultInterface;
import io.quarkus.dev.testing.results.TestResultInterface;
import io.quarkus.dev.testing.results.TestRunResultsInterface;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

/**
 * Writes a Quarkus test run's results as JUnit XML, one {@code TEST-<class>.xml} document per test
 * class, the reports Bazel's test XML is merged from ({@code test_reports.sh}).
 *
 * <p>Each document starts with its XML declaration on a line of its own, which the merge drops.
 */
final class JUnitXmlTestReport {

  private JUnitXmlTestReport() {}

  /**
   * Writes {@code results} into {@code reportsDirectory}.
   *
   * @throws IOException if a report cannot be written
   */
  static void write(TestRunResultsInterface results, Path reportsDirectory) throws IOException {
    Files.createDirectories(reportsDirectory);
    for (TestClassResultInterface testClass : results.getResults().values()) {
      Path report = reportsDirectory.resolve("TEST-" + testClass.getClassName() + ".xml");
      try (OutputStream out = Files.newOutputStream(report)) {
        out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n".getBytes(StandardCharsets.UTF_8));
        XMLStreamWriter xml =
            XMLOutputFactory.newFactory().createXMLStreamWriter(out, StandardCharsets.UTF_8.name());
        writeSuite(xml, testClass);
        xml.flush();
        xml.close();
        out.write('\n');
      } catch (XMLStreamException failure) {
        throw new IOException("Cannot write " + report, failure);
      }
    }
  }

  private static void writeSuite(XMLStreamWriter xml, TestClassResultInterface testClass)
      throws XMLStreamException {
    List<? extends TestResultInterface> results =
        testClass.getResults().stream().filter(JUnitXmlTestReport::isReportedTestCase).toList();
    long tests = results.size();
    long failures = results.stream().filter(result -> result.getState() == TestResultInterface.State.FAILED).count();
    long skipped =
        results.stream().filter(result -> result.getState() == TestResultInterface.State.SKIPPED).count();
    long millis = results.stream().mapToLong(TestResultInterface::getTime).sum();
    xml.writeStartElement("testsuite");
    xml.writeAttribute("name", testClass.getClassName());
    xml.writeAttribute("tests", Long.toString(tests));
    xml.writeAttribute("failures", Long.toString(failures));
    xml.writeAttribute("errors", "0");
    xml.writeAttribute("skipped", Long.toString(skipped));
    xml.writeAttribute("time", seconds(millis));
    for (TestResultInterface result : results) {
      xml.writeStartElement("testcase");
      xml.writeAttribute("classname", testClass.getClassName());
      xml.writeAttribute("name", result.getDisplayName());
      xml.writeAttribute("time", seconds(result.getTime()));
      switch (result.getState()) {
        case FAILED -> writeFailure(xml, result);
        case SKIPPED -> {
          xml.writeEmptyElement("skipped");
        }
        case PASSED -> {}
      }
      if (!result.getLogOutput().isEmpty()) {
        xml.writeStartElement("system-out");
        xml.writeCharacters(xmlText(String.join("\n", result.getLogOutput())));
        xml.writeEndElement();
      }
      xml.writeEndElement();
    }
    xml.writeEndElement();
  }

  /**
   * Whether {@code result} is reported as a test case: every test, and every container whose
   * outcome is its own. A failed container — the class itself, say, when its application does not
   * start — and a skipped one — a class disabled as a whole, whose tests JUnit then never reports —
   * have no test of their own, so each is reported as a test case of its class.
   */
  static boolean isReportedTestCase(TestResultInterface result) {
    return result.isTest()
        || result.getState() == TestResultInterface.State.FAILED
        || result.getState() == TestResultInterface.State.SKIPPED;
  }

  private static void writeFailure(XMLStreamWriter xml, TestResultInterface result)
      throws XMLStreamException {
    xml.writeStartElement("failure");
    List<Throwable> problems = result.getProblems();
    if (!problems.isEmpty()) {
      Throwable first = problems.get(0);
      xml.writeAttribute("type", first.getClass().getName());
      if (first.getMessage() != null) {
        xml.writeAttribute("message", xmlText(first.getMessage()));
      }
      xml.writeCharacters(xmlText(stackTraces(problems)));
    }
    xml.writeEndElement();
  }

  /** The stack traces of {@code problems}, one after another. */
  static String stackTraces(List<Throwable> problems) {
    var text = new StringWriter();
    try (var writer = new PrintWriter(text)) {
      for (Throwable problem : problems) {
        problem.printStackTrace(writer);
      }
    }
    return text.toString();
  }

  /** {@code text} without the control characters XML 1.0 cannot hold, such as terminal escapes. */
  private static String xmlText(String text) {
    return text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
  }

  private static String seconds(long millis) {
    return String.format(Locale.ROOT, "%.3f", millis / 1000.0);
  }
}

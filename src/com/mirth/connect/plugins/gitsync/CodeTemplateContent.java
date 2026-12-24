/*
 * SPDX-License-Identifier: MPL-2.0
 */

package com.mirth.connect.plugins.gitsync;

import com.mirth.connect.client.core.ControllerException;
import com.mirth.connect.model.codetemplates.CodeTemplate;
import com.mirth.connect.model.codetemplates.CodeTemplateLibrary;
import com.mirth.connect.model.converters.ObjectXMLSerializer;
import com.mirth.connect.server.controllers.CodeTemplateController;
import com.mirth.connect.server.controllers.ControllerFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Tells a full code template from one that holds only an ID, and loads full ones.
 *
 * <p>The engine reduces the templates of a library to their IDs before it calls the library save
 * hook. Such a template has no code, so it must never reach Git or a promotion target.
 */
final class CodeTemplateContent {

  private static final Logger logger = LogManager.getLogger(CodeTemplateContent.class);

  private CodeTemplateContent() {}

  /** Returns false if the template holds only an ID. A template with empty code has content. */
  static boolean hasContent(CodeTemplate template) {
    return template.getProperties() != null;
  }

  /** Throws if any template of the library holds only an ID. */
  static void requireContent(CodeTemplateLibrary library) {
    if (library.getCodeTemplates() == null) {
      return;
    }
    for (CodeTemplate template : library.getCodeTemplates()) {
      if (!hasContent(template)) {
        throw new IllegalStateException(
            "Code template "
                + template.getId()
                + " in library '"
                + library.getName()
                + "' has no code on this server");
      }
    }
  }

  /**
   * Returns a copy of the library with the content of its templates as the engine holds them now,
   * in the order that the engine lists them. The engine saves new templates after their library, so
   * a template that it does not hold yet keeps only its ID.
   */
  static CodeTemplateLibrary load(CodeTemplateLibrary library) throws ControllerException {
    CodeTemplateLibrary loaded = library.cloneIfNeeded();
    if (loaded.getCodeTemplates().isEmpty()) {
      return loaded;
    }
    CodeTemplateController controller =
        ControllerFactory.getFactory().createCodeTemplateController();
    Map<String, CodeTemplate> held = new HashMap<>();
    for (CodeTemplate template : controller.getCodeTemplates(null)) {
      held.put(template.getId(), template);
    }
    List<CodeTemplate> templates = new ArrayList<>();
    List<CodeTemplate> found = new ArrayList<>();
    for (CodeTemplate listed : loaded.getCodeTemplates()) {
      CodeTemplate template = held.get(listed.getId());
      if (template != null) {
        found.add(template);
      }
      templates.add(template != null ? template : new CodeTemplate(listed.getId()));
    }
    loaded.setCodeTemplates(found);
    requireContent(loaded);
    loaded.setCodeTemplates(templates);
    loaded.sortCodeTemplates();
    return loaded;
  }

  /**
   * Returns true if the folder holds a library and the full content of exactly the templates that
   * the library lists.
   */
  static boolean isComplete(Path libraryDir) {
    Path libraryXml = libraryDir.resolve("library.xml");
    if (!Files.isRegularFile(libraryXml)) {
      return false;
    }
    try {
      CodeTemplateLibrary library =
          ObjectXMLSerializer.getInstance()
              .deserialize(
                  Files.readString(libraryXml, StandardCharsets.UTF_8), CodeTemplateLibrary.class);
      Set<String> listed = new HashSet<>();
      for (CodeTemplate template : library.getCodeTemplates()) {
        listed.add(template.getId());
      }
      Set<String> full = new HashSet<>();
      for (CodeTemplate template : readTemplates(libraryDir)) {
        if (!hasContent(template)) {
          return false;
        }
        full.add(template.getId());
      }
      return full.equals(listed);
    } catch (Exception e) {
      logger.debug("Could not read the code template library in {}", libraryDir, e);
      return false;
    }
  }

  /** Reads every template file in a library's folder. */
  static List<CodeTemplate> readTemplates(Path libraryDir) throws IOException {
    List<Path> files;
    try (Stream<Path> stream = Files.list(libraryDir)) {
      files = stream.toList();
    }
    List<CodeTemplate> templates = new ArrayList<>();
    for (Path file : files) {
      Path name = file.getFileName();
      if (name == null
          || !name.toString().endsWith(".xml")
          || "library.xml".equals(name.toString())) {
        continue;
      }
      templates.add(
          ObjectXMLSerializer.getInstance()
              .deserialize(Files.readString(file, StandardCharsets.UTF_8), CodeTemplate.class));
    }
    return templates;
  }
}

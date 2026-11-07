package com.clementguillot.quarkifier.model.transport;

/**
 * A dev module of an application model before its directory is resolved: a reloadable workspace
 * artifact and the directory a dev session's generation holds it in.
 *
 * @param modelPath the artifact's path as the model holds it
 * @param name the module's directory name inside a generation
 */
public record DevModuleDeclaration(String modelPath, String name) {}

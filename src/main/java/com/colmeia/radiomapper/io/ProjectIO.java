package com.colmeia.radiomapper.io;

import com.colmeia.radiomapper.model.Project;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.File;
import java.io.IOException;

public final class ProjectIO {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            .enable(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private ProjectIO() {}

    public static void save(Project project, File file) throws IOException {
        nomearPeloArquivo(project, file);
        MAPPER.writeValue(file, project);
    }

    public static Project load(File file) throws IOException {
        Project p = MAPPER.readValue(file, Project.class);
        nomearPeloArquivo(p, file);
        return p;
    }

    /**
     * Dá ao projeto o nome do arquivo, enquanto ele não tiver um próprio.
     *
     * <h3>O problema que isto resolve</h3>
     * Nada no programa nunca atribuiu nome a um projeto — não há tela para
     * isso. O campo nascia como {@link Project#SEM_NOME} e assim permanecia,
     * inclusive dentro do .rmap já salvo. O efeito aparecia longe daqui: o
     * e-mail de alerta imprime {@code Projeto: {projeto}} e chegava dizendo
     * "Projeto sem nome", inútil para quem acompanha mais de uma rede.
     *
     * <p>O nome do arquivo é a melhor resposta disponível sem inventar tela
     * nova: quem salvou como {@code umma.rmap} já decidiu como chama aquilo.
     *
     * <h3>Só sobrescreve o provisório</h3>
     * Um projeto que já tenha nome próprio não é renomeado ao ser salvo com
     * outro nome de arquivo — senão "Salvar como" mudaria, de lambuja, o que
     * aparece nos alertas.
     */
    static void nomearPeloArquivo(Project project, File file) {
        if (project == null || file == null) return;
        String atual = project.getName();
        boolean provisorio = atual == null || atual.isBlank() || Project.SEM_NOME.equals(atual);
        if (!provisorio) return;

        // O arquivo de trabalho automático não é um nome: chamar a rede de
        // "workspace" num e-mail de alerta seria trocar um rótulo inútil por
        // outro. Nesse caso o projeto segue sem nome até alguém dar um.
        if (file.toPath().equals(AutoSaver.WORKSPACE)) return;

        String nome = file.getName();
        int ponto = nome.lastIndexOf('.');
        if (ponto > 0) nome = nome.substring(0, ponto);
        if (!nome.isBlank()) project.setName(nome);
    }
}

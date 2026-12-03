package com.colmeia.radiomapper.io;

import com.colmeia.radiomapper.model.ModeloRadio;
import com.colmeia.radiomapper.util.Log;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Catálogo de modelos de rádio, compartilhado por todos os projetos.
 *
 * <h3>Por que fora do .rmap</h3>
 * O projeto descreve uma rede; o modelo descreve o equipamento que se usa em
 * todas elas. Guardado dentro do projeto, o catálogo sumiria exatamente quando
 * é necessário — ao começar uma rede do zero, com o arquivo ainda em branco.
 * Fica em {@code ~/.radio-mapper/modelos-radio.json}, no mesmo lugar do
 * histórico dos rádios e do cache de tiles.
 *
 * <p>O preço dessa escolha: o catálogo <b>não viaja</b> junto com o .rmap
 * enviado a um colega. Quem recebe o projeto vê os rádios já configurados, mas
 * não os modelos que os geraram.
 */
public final class CatalogoModelos {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * ATENÇÃO À ORDEM: precisa vir DEPOIS de {@link #MAPPER}.
     *
     * O construtor chama {@link #carregar()}, que usa o MAPPER; com esta linha
     * no topo da classe o MAPPER ainda seria null e o erro estouraria dentro do
     * inicializador estático, deixando a classe inutilizável pelo resto da
     * execução. Mesma armadilha já documentada em
     * {@link com.colmeia.radiomapper.history.RadioHistory}.
     */
    public static final CatalogoModelos INSTANCE = new CatalogoModelos();

    @JsonIgnoreProperties(ignoreUnknown = true)
    static final class Envelope {
        public int version = 1;
        public List<ModeloRadio> modelos = new ArrayList<>();
    }

    private final List<ModeloRadio> modelos = new ArrayList<>();
    private final Path file = Paths.get(System.getProperty("user.home"),
                                        ".radio-mapper", "modelos-radio.json");

    private CatalogoModelos() { carregar(); }

    /** Os modelos cadastrados, na ordem em que foram salvos. Cópia rasa. */
    public synchronized List<ModeloRadio> todos() {
        return new ArrayList<>(modelos);
    }

    public synchronized boolean vazio() { return modelos.isEmpty(); }

    public synchronized int quantos() { return modelos.size(); }

    /**
     * Troca o catálogo inteiro e grava. A tela de modelos edita cópias e chama
     * isto uma vez, no OK — assim Cancelar não deixa meia alteração no disco.
     */
    public synchronized void substituir(List<ModeloRadio> novos) {
        modelos.clear();
        if (novos != null) {
            for (ModeloRadio m : novos) {
                if (m != null) modelos.add(m);
            }
        }
        gravar();
    }

    /** Onde o arquivo está, para a tela poder dizer ao usuário. */
    public Path arquivo() { return file; }

    /**
     * Escreve em arquivo temporário e move por cima: queda de energia no meio
     * da gravação não deixa o catálogo truncado.
     */
    private void gravar() {
        try {
            Files.createDirectories(file.getParent());
            Envelope env = new Envelope();
            env.modelos.addAll(modelos);
            File tmp = new File(file.toFile().getAbsolutePath() + ".tmp");
            MAPPER.writeValue(tmp, env);
            Files.move(tmp.toPath(), file, StandardCopyOption.REPLACE_EXISTING);
            Log.info("Modelos de radio gravados: %d", modelos.size());
        } catch (IOException ex) {
            Log.warn("Nao consegui gravar os modelos de radio: %s", ex.getMessage());
        }
    }

    /**
     * Captura Exception, e não só IOException: isto roda dentro do
     * inicializador estático, e o que escapar daqui deixa a classe
     * permanentemente quebrada. Catálogo corrompido custa o catálogo, nunca o
     * programa.
     */
    private void carregar() {
        if (!Files.isRegularFile(file)) return;
        try {
            Envelope env = MAPPER.readValue(file.toFile(), Envelope.class);
            if (env != null && env.modelos != null) {
                for (ModeloRadio m : env.modelos) {
                    if (m != null) modelos.add(m);
                }
                Log.info("Modelos de radio carregados: %d", modelos.size());
            }
        } catch (Exception ex) {
            Log.warn("Nao consegui ler os modelos de radio (%s): %s: %s",
                    file, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }
}

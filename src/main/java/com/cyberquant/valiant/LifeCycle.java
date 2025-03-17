package com.cyberquant.valiant;

public interface LifeCycle {

    void init() throws InterruptedException;

    void destroy();

}
